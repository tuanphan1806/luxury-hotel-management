import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { createHmac, randomUUID } from 'node:crypto';
import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { expect, test } from '@playwright/test';
import { qaProject, verifiedQaPostgres } from '../qa/require-isolation';
import { qaData } from '../qa/room-folio-stay';
import { deliverSignedWebhook, sePayTransactionDate } from '../qa/sepay-fixture';
import { desk, stay, type Invoice, type Payment } from '../stability/settlement';

// Opt-in only. Global setup checks local proxy, private network, dummy credentials and private volume.
function isolatedStack() {
  const pg = ['exec', '-i', verifiedQaPostgres(), 'psql', '-XAtq', '-U', 'hotel_qa', '-d', 'hotel_qa',
    '-v', 'ON_ERROR_STOP=1'];
  const project = qaProject();
  expect(project).toMatch(/^hotel-isolated-qa-\d{3}$/);
  expect(process.env.QA_ALLOW_BACKEND_KILL).toBe(project);
  const docker = (...args: string[]) => execFileSync('docker', args, { encoding: 'utf8', timeout: 20000 }).trim();
  const [backend] = JSON.parse(docker('inspect', project + '-backend-1'));
  expect(backend.Id).toMatch(/^[a-f0-9]{64}$/);
  expect(backend.Config.Labels['com.docker.compose.service']).toBe('backend');
  expect(backend.Config.Labels['com.docker.compose.project']).toBe(project);
  expect(Object.keys(backend.NetworkSettings.Networks)).toEqual([project + '_qa']);
  const sql = (input: string) => execFileSync('docker', pg, { encoding: 'utf8', input: input + ';\n', timeout: 15000 }).trim();
  return { pg, docker, sql, backend: backend.Id as string };
}

const stages = ['before ingest commit', 'after RECEIVED', 'after PROCESSING', 'before payment update',
  'during journal write', 'during refund obligation', 'after commit before client response', 'during retry',
  'during refund obligation with changed receipt', 'during refund obligation with conflicting TK'] as const;

for (const stage of stages) test(stage, async ({ request }) => {
  test.setTimeout(210000);
  const { sql, pg, docker, backend } = isolatedStack();
  const s = await stay(request);
  const rid = s.booking.id;
  expect(Number.isSafeInteger(rid)).toBe(true);
  const payment = await qaData<Payment & { transferContent: string }>(
    await s.post('/api/payments/create', s.tender(await s.balance())));
  const id = Date.now();
  const hook = process.env.E2E_QA_API + '/api/payments/sepay/webhook';
  const refundWrite = stage.startsWith('during refund obligation');
  const extra = refundWrite ? 12345 : 0;
  const amount = payment.expectedAmount + extra;
  const body = JSON.stringify({ id, gateway: 'TPBank', transactionDate: sePayTransactionDate(),
    accountNumber: process.env.QA_MERCHANT_BANK_ACCOUNT, transferType: 'in', transferAmount: amount,
    content: payment.transferContent, referenceCode: 'QA-RESTART-' + id, accumulated: 0 });
  const send = () => {
    const timestamp = Math.floor(Date.now() / 1000).toString();
    const sig = createHmac('sha256', process.env.QA_SEPAY_WEBHOOK_SECRET!).update(timestamp + '.' + body).digest('hex');
    return request.post(hook, { data: body, headers: { 'Content-Type': 'application/json',
      'X-SePay-Timestamp': timestamp, 'X-SePay-Signature': 'sha256=' + sig } });
  };
  // Give the test payment enough time for cold starts without changing its amount.
  sql("UPDATE payment_transactions SET expires_at=expires_at+interval '10 minutes', expires_at_utc=expires_at_utc+interval '10 minutes' WHERE reservation_id="+rid+" AND status='PENDING'");
  const event = ' FROM payment_provider_events WHERE provider_event_id=\'' + id + '\'';
  const status = () => sql('SELECT status' + event);
  const totals = () => sql(`SELECT count(*),sum(coalesce(p.received_amount,0)),sum(coalesce(p.accepted_amount,0)),
    (SELECT count(*) FROM payment_refunds WHERE reservation_id=${rid}) FROM payment_transactions p WHERE p.reservation_id=${rid}`);
  const journal = () => sql(`SELECT count(*),sum(j.total_debit),sum(j.total_credit)
    FROM financial_journal_entries j JOIN payment_transactions p ON p.id=j.source_id
    WHERE p.reservation_id=${rid} AND j.source_type='PAYMENT_TRANSACTION'`);
  const afterCommit = stage === 'after commit before client response';
  const retry = stage === 'during retry';
  const beforeIngest = stage === 'before ingest commit';
  const received = stage === 'after RECEIVED';
  const processing = stage === 'after PROCESSING';
  const paymentWrite = stage === 'before payment update';
  const table = beforeIngest || received ? 'payment_provider_events' :
    refundWrite ? 'payment_refunds' : paymentWrite ? 'payment_transactions' : 'financial_journal_lines';
  const timing = beforeIngest ? 'BEFORE INSERT' : received || paymentWrite ? 'BEFORE UPDATE' : 'AFTER INSERT';
  const condition = beforeIngest || received ? `NEW.provider_event_id='${id}' AND NEW.status='${received ? 'PROCESSING' : 'RECEIVED'}'`
    : paymentWrite || refundWrite ? 'NEW.reservation_id=' + rid : 'true';
  const gate = 'qa_restart_' + id;
  const lock = 3131001;
  const barrier = spawn('docker', pg, { stdio: 'pipe' });
  const ended = once(barrier, 'exit');
  let installed = false;
  let stopped = false;
  const relay = createServer();
  let client: Promise<string> | undefined;
  let inFlight: Promise<unknown> | undefined;
  try {
    const line = once(barrier.stdout, 'data');
    const block = processing ? 'SELECT id FROM reservations WHERE id=' + rid + ' FOR UPDATE'
      : 'SELECT 1 FROM pg_advisory_xact_lock(' + lock + ')';
    barrier.stdin.write('BEGIN; ' + block + ';\n');
    expect(String((await line)[0]).trim()).toBe(processing ? String(rid) : '1');
    if (afterCommit) {
      // Hold the upstream reply at a loopback relay. The sender never gets an acknowledgment.
      const upstream = new Promise<void>((resolve, reject) => {
        relay.once('request', (_, response) => {
          send().then(async result => {
            expect(result.status()).toBe(200);
            expect(await result.json()).toEqual({ success: true });
            resolve();
            relay.once('close', () => response.destroy());
          }).catch(reject);
        });
      });
      relay.listen(0, '127.0.0.1');
      await once(relay, 'listening');
      client = fetch('http://127.0.0.1:' + (relay.address() as AddressInfo).port, {method:'POST'})
        .then(() => 'acknowledged', () => 'lost');
      await upstream;
      expect(status()).toBe('PROCESSED');
      expect(totals()).toBe('1|' + amount + '|' + amount + '|0');
    } else {
      if (!processing) {
        const setup = (action: string) => sql(`CREATE OR REPLACE FUNCTION ${gate}() RETURNS trigger LANGUAGE plpgsql AS $$
          BEGIN IF ${condition} THEN ${action}; END IF; RETURN NEW; END; $$`);
        const pause = 'PERFORM pg_advisory_xact_lock(' + lock + ')';
        setup(retry ? "RAISE EXCEPTION 'QA transient journal failure'" : pause);
        sql(`CREATE TRIGGER ${gate} ${timing} ON ${table} FOR EACH ROW EXECUTE FUNCTION ${gate}()`);
        installed = true;
        if (retry) {
          expect((await send()).ok()).toBe(false);
          await expect.poll(status).toBe('FAILED_RETRYABLE');
          setup(pause);
          sql("UPDATE payment_provider_events SET next_retry_at_utc=now()-interval '1 second' WHERE provider_event_id='"+id+"'");
        }
      }
      inFlight = send().catch(() => undefined);
      const waiting = () => sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND "
        + (processing ? "lower(query) LIKE '%reservations%'" : "wait_event='advisory'"));
      await expect.poll(waiting, { timeout: 12000, intervals: [150] }).toBe('1');
      expect(status()).toBe(beforeIngest ? '' : received ? 'RECEIVED' : 'PROCESSING');
      expect(totals()).toBe('1|0|0|0');
    }
    console.log('cut', stage, status() || 'not durable', totals());
    docker('kill', '--signal=KILL', backend);
    stopped = true;
    expect(docker('inspect', '-f', '{{.State.ExitCode}}', backend)).toBe('137');
  } finally {
    relay.closeAllConnections();
    if (relay.listening) relay.close();
    barrier.stdin.end('ROLLBACK;\n');
    try {
      await ended;
      await inFlight;
      if (installed) sql(`SET lock_timeout='10s'; DROP TRIGGER ${gate} ON ${table}; DROP FUNCTION ${gate}()`);
    } finally {
      if (stopped) docker('start', backend);
    }
  }
  if (client) expect(await client).toBe('lost');
  await expect.poll(() => docker('inspect', '-f', '{{.State.Health.Status}}', backend),
    { timeout: 135000, intervals: [2000] }).toBe('healthy');
  if (beforeIngest) {
    expect(status()).toBe('');
    expect(totals()).toBe('1|0|0|0');
    expect((await send()).status()).toBe(200); // No durable record or ACK. Redelivery is necessary.
  }
  await expect.poll(status, { timeout: 36000, intervals: [1000] }).toBe('PROCESSED');
  for (const res of await Promise.all([send(), send()])) expect(res.status()).toBe(200);
  expect(sql('SELECT count(*)' + event)).toBe('1');
  expect(totals()).toBe('1|' + amount + '|' + payment.expectedAmount + '|' + Number(refundWrite));
  expect(journal()).toBe('1|' + amount + '|' + amount);
  const current = await desk(request);
  if (refundWrite) {
    const rows = await current.read<{bookingId:number; refundId:string; refundCode:string; amount:number}[]>('/api/payments/refunds/pending');
    const refunds = rows.filter(row => row.bookingId === rid);
    expect(refunds).toHaveLength(1);
    const [refund] = refunds;
    expect(refund.amount).toBe(extra);
    expect((await current.patch(s.checkout, {})).ok()).toBe(false);
    await qaData(await request.put(process.env.E2E_QA_API + '/api/payments/refunds/' + refund.refundId + '/recipient',
      {headers:{ Authorization: 'Bearer ' + current.token, 'Idempotency-Key': 'qa-recipient-' + id },
        data:{bankCode:'TPB', bankName:'TPBank', accountNumber:'1234567890', accountHolderName:'QA HOTEL'}}));
    const manual = '/api/payments/refund/' + refund.refundId + '/manual-details';
    type Details = {refundVersion:number; refundQrCodeUrl?:string; payoutReconciliationRequired:boolean};
    const begin = '/api/reservation-operations/refunds/' + refund.refundId + '/begin';
    const screen = randomUUID();
    const before = await current.read<Details>(manual);
    expect((await current.post(begin, {version: before.refundVersion, screen})).status()).toBe(400);
    type Pending = {refundId:string; refundVersion:number; transactionId:string; amount:number; refundChannel:string;
      receiptPayerKey:string; verificationRequired:boolean};
    const pending = (await current.read<Pending[]>('/api/payments/refunds/pending')).find(r => r.refundId === refund.refundId)!;
    expect(pending.verificationRequired).toBe(true);
    await qaData(await current.post('/api/reservation-operations/refunds/' + refund.refundId + '/verify-payout', {
      version: pending.refundVersion, paymentId: pending.transactionId, amount: pending.amount, channel: pending.refundChannel,
      payer: 'QA HOTEL', receiver: 'QA HOTEL', payerKey: pending.receiptPayerKey, receiverKey: pending.receiptPayerKey,
      verified: true, basis: 'QA-RECEIPT-' + rid,
      account: {bankCode:'TPB', bankName:'TPBank', accountNumber:'1234567890', accountHolderName:'QA HOTEL'},
    }));
    const version = (await current.read<Details>(manual)).refundVersion;
    const issued = await qaData<Details & {transferContent:string}>(await current.post(begin,{version,screen}));
    expect(issued.refundQrCodeUrl).toBeTruthy();
    expect(issued.transferContent).toContain(refund.refundCode);
    const debit = {id:Date.now(), gateway:'TPBank', transactionDate:sePayTransactionDate(),
      accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT, content:issued.transferContent, transferType:'out',
      transferAmount:extra, accumulated:0, referenceCode:'QA-RESTART-OUT-' + id};
    // Recreate the old OUT receipt format using a real signed test delivery
    // with its outer transaction rolled back. Only the synthetic QA row is changed.
    const debitEvent = " FROM payment_provider_events WHERE provider_event_id='" + debit.id + "'";
    const fail = 'qa_out_' + id;
    sql(`CREATE FUNCTION ${fail}() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RAISE EXCEPTION 'QA debit rollback'; END; $$;
        CREATE TRIGGER ${fail} BEFORE UPDATE ON payment_refunds FOR EACH ROW EXECUTE FUNCTION ${fail}()`);
    try {
      const raw = JSON.stringify(debit);
      const ts = Math.floor(Date.now()/1000).toString();
      const signature = createHmac('sha256',process.env.QA_SEPAY_WEBHOOK_SECRET!).update(ts+'.'+raw).digest('hex');
      const rejected = await request.post(hook,{data:raw,headers:{'Content-Type':'application/json',
        'X-SePay-Timestamp':ts, 'X-SePay-Signature':'sha256='+signature}});
      expect(rejected.ok()).toBe(false);
      await expect.poll(()=>sql('SELECT status'+debitEvent)).toBe('FAILED_RETRYABLE');
    } finally { sql(`DROP TRIGGER ${fail} ON payment_refunds; DROP FUNCTION ${fail}()`); }
    // Distinguish an actual legacy record from a changed row whose stored digest must still be checked.
    const legacy = stage === 'during refund obligation';
    const oldFields = legacy ? 'verified_receipt_hash=NULL,compact_payload_hash=NULL,refund_attempt=NULL,' : '';
    sql(`UPDATE payment_provider_events SET ${oldFields}payment_code=NULL,message='Đã nhận sự kiện từ sepay_webhook',
           next_retry_at_utc=now()-interval '1 second' WHERE provider_event_id='${debit.id}' AND status='FAILED_RETRYABLE'`);
    await expect.poll(()=>sql('SELECT status'+debitEvent), {timeout:24000,intervals:[1000]}).toBe('REVIEW_REQUIRED');
    expect(sql('SELECT count(*) FROM financial_journal_entries WHERE source_id IN (SELECT id'+debitEvent+')')).toBe('0');
    const held = await current.read<Details>(manual);
    expect(held.payoutReconciliationRequired).toBe(true);
    expect(held.refundQrCodeUrl).toBeFalsy();
    expect((await current.post(begin,{version:held.refundVersion,screen})).ok()).toBe(false);
    if (stage === 'during refund obligation with conflicting TK') {
      await deliverSignedWebhook(request, {...debit,content:debit.content+' TK9'});
    }
    expect(sql('SELECT status'+debitEvent)).toBe('REVIEW_REQUIRED');
    for (let n = 0; n < 2; n++) await deliverSignedWebhook(request, debit);
    if (!legacy) {
      expect(sql('SELECT status'+debitEvent)).toBe('REVIEW_REQUIRED');
      expect(sql('SELECT count(*) FROM financial_journal_entries WHERE source_id IN (SELECT id'+debitEvent+')')).toBe('0');
      expect(sql("SELECT count(*) FROM payment_refunds WHERE status='SUCCEEDED' AND reservation_id="+rid)).toBe('0');
      expect((await current.patch(s.checkout, {})).ok()).toBe(false);
      return;
    }
    expect(sql('SELECT status'+debitEvent)).toBe('PROCESSED');
    expect(sql('SELECT count(*) FROM financial_journal_entries j JOIN payment_refunds r ON r.id=j.refund_id WHERE r.reservation_id='+rid+" AND j.posting_kind='REFUND_COMPLETED'")).toBe('1');
    expect(sql("SELECT status,amount FROM payment_refunds WHERE reservation_id="+rid)).toBe('SUCCEEDED|' + extra);
  }
  await qaData(await current.patch(s.checkout, {}));
  const invoice = await current.read<Invoice>('/api/reservations/' + rid + '/invoice');
  expect(invoice).toMatchObject({grossPaidAmount:amount,netPaidAmount:payment.expectedAmount,completedRefundAmount:extra,
    totalAmount:payment.expectedAmount,balanceAmount:0});
  console.log('recovered', stage, status(), totals(), journal(), 'invoice', invoice.totalAmount);
});
