import {test,expect} from '@playwright/test';
import {execFileSync} from 'node:child_process';
import {stay,cashier,prepareRefund,type Refund} from './settlement';
import {qaData} from '../qa/room-folio-stay';
import {verifiedQaPostgres} from '../qa/require-isolation';

function sql(stmt:string){
 return execFileSync('docker',['exec','-i',verifiedQaPostgres(),'psql','-XAtq','-U','hotel_qa','-d','hotel_qa','-v','ON_ERROR_STOP=1'],{encoding:'utf8',input:stmt+';\n'}).trim();
}
test('REG14 · verify unpaid and release a disabled owner without erasing the original cash duty',async({request})=>{
 const booking=await stay(request);
 const previous=await cashier(request,booking);
 const s=await prepareRefund(booking,37000,previous.post);
 const old=await previous.begin(s.refund);
 const username=previous.user.username;
 expect(username).toMatch(/^qa_shift_[a-f0-9]+$/);
 const where=" WHERE username='"+username+"' AND type='STAFF'";
 const user=sql("UPDATE users SET status='INACTIVE',security_version=security_version+1"+where+" AND status='ACTIVE' RETURNING id");
 expect(user).toMatch(/^\d+$/);
 const blocked=(await previous.complete(old)).status();
 expect([401,403]).toContain(blocked);
 expect((await s.complete(old)).status()).toBe(409);
 const release='/api/reservation-operations/refunds/'+old.refundId+'/release-cash';
 const evidence={version:old.refundVersion,reason:'QA xác minh tài khoản ngừng làm việc, kiểm tra quỹ và khách chưa nhận tiền',confirmedUnpaid:true};
 expect([400,409]).toContain((await s.post(release,{...evidence,confirmedUnpaid:false})).status());
 const fresh=await qaData<Refund>(await s.post(release,evidence));
 const next=await cashier(request,s);
 const mine=await next.begin(fresh);
 expect((await s.complete(old)).status()).toBe(409);
 expect(await qaData<Refund>(await next.complete(mine))).toMatchObject({status:'SUCCEEDED',amount:37000});
 const oldShift='/api/accounting/cashier-shifts/'+previous.close.shiftId;
 const newShift='/api/accounting/cashier-shifts/'+next.close.shiftId;
 expect(await s.read(oldShift)).toMatchObject({status:'OPEN',cashIncomeAmount:s.paid,cashRefundAmount:0});
 expect(await s.read(newShift)).toMatchObject({status:'OPEN',expectedCashAmount:-37000,cashRefundAmount:37000});
 const list=async()=> (await s.read<{content:{id:number}[]}>('/api/accounting/cashier-shifts?page=0&size=20')).content;
 expect((await list()).find(row=>row.id===next.close.shiftId)).toMatchObject({
   expectedCashAmount:-37000,cashIncomeAmount:0,cashRefundAmount:37000});
 await next.close();
 expect(await s.read(newShift)).toMatchObject({status:'CLOSED',expectedCashAmount:-37000,
   cashIncomeAmount:0,cashRefundAmount:37000});
 expect(sql('SELECT expected_cash_amount,counted_cash_amount IS NULL,variance_amount IS NULL FROM cashier_shifts WHERE id='+next.close.shiftId)).toBe('-37000|t|t');
 const detail=await s.read<Record<string,number>>(newShift);
 expect((await list()).find(row=>row.id===next.close.shiftId)).toMatchObject({
   status:'CLOSED',expectedCashAmount:-37000,cashIncomeAmount:0,cashRefundAmount:37000,
   transferIncomeAmount:detail.transferIncomeAmount,transferRefundAmount:detail.transferRefundAmount,
   totalIncomeAmount:detail.totalIncomeAmount,totalRefundAmount:detail.totalRefundAmount,netAmount:detail.netAmount});
 expect(await s.close()).toMatchObject({grossPaidAmount:s.paid,completedRefundAmount:37000,netPaidAmount:s.paid-37000});
 expect(sql("SELECT count(*) FROM cash_movements m JOIN payment_refunds r ON r.id=m.refund_id "+
   "AND r.reservation_id=m.reservation_id AND r.cash_claim_user_id=m.created_by AND r.cash_claim_shift_id=m.cashier_shift_id "+
   "WHERE m.reservation_id="+s.booking.id+" AND m.direction='OUT' AND m.amount=37000 AND m.cashier_shift_id="+next.close.shiftId+
   " AND m.created_by<>"+user)).toBe('1');
 expect(sql("SELECT count(*) FROM reservation_audit_logs WHERE target_type='PAYMENT_REFUND' AND reservation_id="+s.booking.id+" AND actor_user_id="+user)).toMatch(/^[1-9]\d*$/);
 console.log('inactive',blocked,'one refund on new shift, previous drawer preserved',s.booking.id);
});
