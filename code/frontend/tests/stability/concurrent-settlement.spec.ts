import { randomUUID } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { expect, test } from '@playwright/test';
import { verifiedQaPostgres } from '../qa/require-isolation';
import { qaData, walkInBody, type QaStay } from '../qa/room-folio-stay';
import { deliverSignedWebhook, sePayTransactionDate } from '../qa/sepay-fixture';
import { desk, type Balance, type Invoice, type Payment } from './settlement';

test('50 pairs of walk-ins, replacement QRs and duplicate signed receipts leave one sale each',async({request})=>{
  test.setTimeout(360000);
  const db=verifiedQaPostgres();
  const a=await desk(request);
  const b=await desk(request,'staff2');
  const ids:number[]=[];
  let total=0;
  const eventBase=Date.now();
  for(let i=0;i<50;i++){
    // Each pair sends four signed notifications. Stay below the real 120/minute limit.
    if (i>0) await new Promise(resolve=>setTimeout(resolve,2100));
    const rooms=(await a.rooms()).slice(0,i%5===0?2:1);
    expect(rooms).toHaveLength(i%5===0?2:1);
    const checkIn='/api/reservations/walk-in/v2';
    const pair=await Promise.all([a.post(checkIn,walkInBody(rooms,'QA Desk A')),
      b.post(checkIn,walkInBody([...rooms].reverse(),'QA Desk B'))]);
    expect(pair.map(r=>r.status()).sort()).toEqual([201,409]);
    const {reservation}=await qaData<{reservation:QaStay}>(pair.find(r=>r.ok())!);
    const id=reservation.id;
    expect(Number.isSafeInteger(id)).toBe(true);
    ids.push(id);
    const path='/api/reservations/'+id;
    const read=()=>a.read<Balance>(path+'/checkout-reconciliation');
    const balance=await read();
    const amount=balance.outstandingAmount;
    expect(amount).toBeGreaterThan(0);
    const data={bookingId:id,purpose:'FINAL_PAYMENT',expectedAmount:amount,paymentRevision:balance.paymentRevision};
    const create='/api/payments/create';
    const key=randomUUID();
    const attempts=await Promise.all([a.post(create,data,key),b.post(create,data),a.post(create,data,key)]);
    const old=await qaData<Payment>(attempts[0]);
    for(const response of attempts) expect(await qaData<Payment>(response)).toMatchObject({
      transactionId:old.transactionId,status:'PENDING',expectedAmount:amount});
    const abandon='/api/payments/result/'+old.transactionId+'/abandon';
    const cancelled=await Promise.all([a.post(abandon,{}),b.post(abandon,{})]);
    expect(cancelled.map(r=>r.status())).toEqual([204,204]);
    expect((await a.post(create,data,key)).status()).toBe(409);
    const qr=await qaData<Payment & {transferContent:string}>(await a.post(create,data));
    expect(qr.transactionId).not.toBe(old.transactionId);
    expect(qr.expectedAmount).toBe(amount);
    const payload={id:eventBase+i,gateway:'TPBank',transactionDate:sePayTransactionDate(),
      accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,code:null,content:qr.transferContent,
      transferType:'in',transferAmount:amount,accumulated:0,subAccount:null,referenceCode:'QA-DOUBLE-'+eventBase+'-'+id};
    await Promise.all([deliverSignedWebhook(request,payload),deliverSignedWebhook(request,payload)]);
    expect(await read()).toMatchObject({outstandingAmount:0,acceptedAmount:amount,refundPending:false});
    await qaData(await a.patch('/api/reservations/check-out/'+id,{}));
    expect(await a.read<Invoice>(path+'/invoice')).toMatchObject({grossPaidAmount:amount,netPaidAmount:amount,
      totalAmount:amount,completedRefundAmount:0,balanceAmount:0});
    // A balanced ledger can still belong to the wrong reservation. Check sources
    // and the physical room set before either desk reuses the rooms.
    for (const tx of [old,qr]) expect(tx.transactionId).toMatch(/^[a-f0-9-]{36}$/i);
    for (const room of rooms) expect(Number.isSafeInteger(room.id)).toBe(true);
    const links = execFileSync('docker',['exec',db,'psql','-XAtq','-U','hotel_qa','-d','hotel_qa','-v','ON_ERROR_STOP=1','-c',
      `BEGIN READ ONLY;
       SELECT (SELECT count(*) FROM reservations WHERE id=${id} AND status='CHECKED_OUT'),
              (SELECT count(*) FROM reservation_rooms s JOIN reservation_room_types t ON t.id=s.reservation_room_type_id
                WHERE t.reservation_id=${id}),
              (SELECT count(DISTINCT s.room_id) FROM reservation_rooms s JOIN reservation_room_types t ON t.id=s.reservation_room_type_id
                WHERE t.reservation_id=${id} AND s.room_id IN (${rooms.map(r=>r.id).join(',')}) AND s.status='CHECKED_OUT'),
              (SELECT count(*) FROM payment_transactions WHERE reservation_id=${id}),
              (SELECT count(*) FROM payment_transactions WHERE reservation_id=${id} AND id='${old.transactionId}'
                AND status='CANCELLED' AND expected_amount=${amount} AND coalesce(received_amount,0)=0),
              (SELECT count(*) FROM payment_refunds WHERE reservation_id=${id}),
              (SELECT count(*) FROM reservation_invoices WHERE reservation_id=${id} AND total_amount=${amount} AND balance_amount=0),
              (SELECT count(*) FROM financial_journal_entries j JOIN payment_transactions p ON j.source_id=p.id
                JOIN payment_provider_events e ON e.payment_transaction_id=p.id
                WHERE p.reservation_id=${id} AND j.source_type='PAYMENT_TRANSACTION' AND j.reservation_id=${id}
                AND p.id='${qr.transactionId}' AND p.status='SUCCESS' AND p.expected_amount=${amount}
                AND j.payment_transaction_id=p.id AND j.provider_event_id=e.id AND j.posting_kind='PAYMENT_RECEIVED'
                AND e.provider_event_id='${payload.id}' AND e.status='PROCESSED' AND e.amount=${amount}
                AND p.received_amount=${amount} AND p.accepted_amount=${amount}
                AND j.total_debit=${amount} AND j.total_credit=${amount}),
              (SELECT count(*) FROM financial_journal_entries j JOIN reservation_invoices i ON j.invoice_id=i.id
                WHERE i.reservation_id=${id} AND j.reservation_id=i.reservation_id AND j.source_id=i.id::text
                AND j.source_type='RESERVATION_INVOICE' AND j.posting_kind='INVOICE_RECOGNIZED'
                AND j.total_debit=j.total_credit AND j.total_debit=i.total_amount+coalesce(i.discount_amount,0));
       COMMIT`],{encoding:'utf8'});
    expect(links.trim()).toBe([1,rooms.length,rooms.length,2,1,0,1,1,1].join('|'));
    total+=amount;
    for(const r of rooms) await qaData(await a.patch('/api/rooms/'+r.id+'/cleaning-status?cleaningStatus=CLEAN&expectedVersion='+(await a.read<{version:number}>('/api/rooms/'+r.id)).version,{}));
    if((i+1)%10===0) console.log('verified pairs',i+1,'VND',total);
  }
  expect(new Set(ids).size).toBe(50);
  const result=execFileSync('docker',['exec',db,'psql','-XAtq','-U','hotel_qa','-d','hotel_qa','-v','ON_ERROR_STOP=1','-c',
    `BEGIN READ ONLY;
    SELECT count(*),count(DISTINCT reservation_id),count(*) FILTER (WHERE status='SUCCESS'),
           count(*) FILTER (WHERE status='CANCELLED'),sum(received_amount),sum(accepted_amount),sum(refund_required_amount)
    FROM payment_transactions WHERE reservation_id IN (${ids.join(',')}); COMMIT`],{encoding:'utf8'});
  expect(result.trim()).toBe([100,50,50,50,total,total,0].join('|'));
});
