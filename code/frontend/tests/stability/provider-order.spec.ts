import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { test, expect } from '@playwright/test';
import { verifiedQaPostgres } from '../qa/require-isolation';
import { sePayTransactionDate, settleThroughSignedWebhook } from '../qa/sepay-fixture';
import { qaData } from '../qa/room-folio-stay';
import { reserveDeposit } from './deposit';
import { stay, type Payment } from './settlement';

const pg = () => ['exec','-i',verifiedQaPostgres(),'psql','-XAtq','-U','hotel_qa','-d','hotel_qa','-v','ON_ERROR_STOP=1'];
function sql(statement: string) {
  return execFileSync('docker',pg(),{encoding:'utf8',input:statement+';\n'}).trim();
}

test('on-time deposits delivered after expiry only recover fully funded reservations',async({request})=>{
  test.setTimeout(100000);
  const rows=[];
  for(const mode of ['short','exact','first-second'] as const){
    const d=await reserveDeposit(request,undefined,rows.length+18);
    const id=d.reservation.id;
    expect(Number.isSafeInteger(id)).toBe(true);
    // Move only this synthetic payment window. Let the real expiry job release inventory.
    const paidAt=sql(`BEGIN;
      SET LOCAL TIME ZONE 'UTC';
      UPDATE payment_transactions SET created_at=date_trunc('second',localtimestamp)-interval '30 seconds'+interval '500 milliseconds',
        expires_at=localtimestamp-interval '2 seconds', expires_at_utc=now()-interval '2 seconds'
        WHERE reservation_id=${id} AND status='PENDING';
      UPDATE room_holds SET expires_at=localtimestamp-interval '2 seconds'
        WHERE reservation_room_type_id IN (SELECT id FROM reservation_room_types WHERE reservation_id=${id});
      SELECT to_char((created_at AT TIME ZONE 'UTC' AT TIME ZONE 'Asia/Ho_Chi_Minh')+interval '${mode==='first-second'?0:10} seconds','YYYY-MM-DD HH24:MI:SS')
        FROM payment_transactions WHERE reservation_id=${id}; COMMIT`);
    rows.push({d,id,paidAt,mode});
  }
  for (const {d,id,mode,paidAt} of rows) {
    const state = () => sql(`SELECT concat_ws(',',r.status,h.status,p.status,p.accepted_amount,p.refund_required_amount)
      FROM reservations r JOIN reservation_room_types t ON t.reservation_id=r.id
      JOIN room_holds h ON h.reservation_room_type_id=t.id JOIN payment_transactions p ON p.reservation_id=r.id WHERE r.id=${id}`);
    await expect.poll(state,{timeout:75000,intervals:[1000]}).toContain('CANCELLED,EXPIRED,CANCELLED');
    const amount=d.payment.expectedAmount-(mode==='short'?1:0);
    await settleThroughSignedWebhook(request,d.payment,id,amount,paidAt);
    console.log('deposit',mode,amount,state());
    expect.soft(sql(`SELECT count(*) FROM audit_notification_outbox WHERE reservation_id=${id}
      AND notification_type='BOOKING_CONFIRMATION'`)).toBe(mode==='short'?'0':'1');
    expect.soft(state()).toBe(mode==='short'?'CANCELLED,EXPIRED,SUCCESS,0,'+amount:'DRAFT,CONVERTED,SUCCESS,'+amount+',0');
  }
});

test('concurrent cancellation and payment leave one receipt and at most one refund',async({request})=>{
  test.setTimeout(60000);
  const s=await stay(request);
  const id=s.booking.id;
  expect(Number.isSafeInteger(id)).toBe(true);
  const payment=await qaData<Payment & {transferContent:string;transactionReference:string}>(await s.post('/api/payments/create',s.tender(await s.balance())));
  const cancel=()=>s.post('/api/payments/result/'+payment.transactionId+'/abandon',{});
  const barrier=spawn('docker',pg(),{stdio:'pipe'});
  const done=once(barrier,'exit');
  try {
    barrier.stdin.write('BEGIN; SELECT id FROM reservations WHERE id='+id+' FOR UPDATE;\n');
    expect(String((await once(barrier.stdout,'data'))[0]).trim()).toBe(String(id));
    const paid=settleThroughSignedWebhook(request,payment,11000+id,undefined,sePayTransactionDate());
    const held=expect.poll(()=>sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND lower(query) LIKE '%reservations%'"),{timeout:5000}).toBe('1');
    await held;
    const result=Promise.all([paid,cancel()]);
    barrier.stdin.end('SELECT pg_sleep(0.4); ROLLBACK;\n');
    expect((await result)[1].status()).toBe(204);
    expect(await s.balance()).toMatchObject({outstandingAmount:0,acceptedAmount:payment.expectedAmount,refundPending:false});
    await s.close();
  } finally {
    if(!barrier.stdin.writableEnded) barrier.stdin.end('ROLLBACK;\n');
    expect((await done)[0]).toBe(0);
  }
});

test('a timely deposit arriving after its deadline before the expiry job uses the same recovery checks',async({request})=>{
  test.setTimeout(20000);
  const d=await reserveDeposit(request,undefined,24);
  const id=d.reservation.id;
  expect(Number.isSafeInteger(id)).toBe(true);
  const paidAt=sql(`BEGIN;
      SET LOCAL TIME ZONE 'UTC';
      UPDATE payment_transactions SET created_at=localtimestamp-interval '30 seconds', expires_at_utc=now()-interval '2 seconds'
        WHERE reservation_id=${id} AND status='PENDING';
      UPDATE room_holds SET expires_at=localtimestamp-interval '2 seconds'
        WHERE reservation_room_type_id IN (SELECT id FROM reservation_room_types WHERE reservation_id=${id});
      SELECT to_char((created_at AT TIME ZONE 'UTC' AT TIME ZONE 'Asia/Ho_Chi_Minh')+interval '10 seconds','YYYY-MM-DD HH24:MI:SS')
        FROM payment_transactions WHERE reservation_id=${id} AND status='PENDING'; COMMIT`);
  expect(paidAt).toHaveLength(19);
  await settleThroughSignedWebhook(request,d.payment,id,undefined,paidAt);
  expect.soft(sql(`SELECT count(*) FROM audit_notification_outbox WHERE reservation_id=${id}
    AND notification_type='BOOKING_CONFIRMATION'`)).toBe('1');
  expect(sql(`SELECT concat_ws(',',r.status,h.status,p.status,p.accepted_amount,p.refund_required_amount)
      FROM reservations r JOIN reservation_room_types t ON t.reservation_id=r.id
      JOIN room_holds h ON h.reservation_room_type_id=t.id JOIN payment_transactions p ON p.reservation_id=r.id WHERE r.id=${id}`))
    .toBe('DRAFT,CONVERTED,SUCCESS,'+d.payment.expectedAmount+',0');
});
