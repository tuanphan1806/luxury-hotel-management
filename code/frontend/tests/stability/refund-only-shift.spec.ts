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
 const evidence={...await s.claimBody(old),reason:'QA xác minh tài khoản ngừng làm việc, kiểm tra quỹ và khách chưa nhận tiền',confirmedUnpaid:true};
 expect([400,409]).toContain((await s.post(release,{...evidence,confirmedUnpaid:false})).status());
 const fresh=await qaData<Refund>(await s.post(release,evidence));
 expect(fresh).toMatchObject({cashClaimedBy:'admin',cashSource:'OFF_SHIFT',mayHandOver:false});
 const next=await cashier(request,s);
 expect((await next.tryBegin(fresh)).status()).toBe(409);
 expect((await s.complete(old)).status()).toBe(409);
 const oldShift='/api/accounting/cashier-shifts/'+previous.close.shiftId;
 const newShift='/api/accounting/cashier-shifts/'+next.close.shiftId;
 expect(await s.read(oldShift)).toMatchObject({status:'OPEN',cashIncomeAmount:s.paid,cashRefundAmount:0});
 expect(await s.read(newShift)).toMatchObject({status:'OPEN',expectedCashAmount:0,cashRefundAmount:0});
 const active=await s.awaitPermit(fresh);
 expect(await qaData<Refund>(await s.complete(active))).toMatchObject({status:'SUCCEEDED',amount:37000,cashSource:'OFF_SHIFT'});
 const list=async()=> (await s.read<{content:{id:number}[]}>('/api/accounting/cashier-shifts?page=0&size=20')).content;
 expect((await list()).find(row=>row.id===next.close.shiftId)).toMatchObject({
   expectedCashAmount:0,cashIncomeAmount:0,cashRefundAmount:0});
 await next.close();
 expect(await s.read(newShift)).toMatchObject({status:'CLOSED',expectedCashAmount:0,
   countedCashAmount:null,varianceAmount:null,
   cashIncomeAmount:0,cashRefundAmount:0});
 expect(sql('SELECT expected_cash_amount,counted_cash_amount IS NULL,variance_amount IS NULL FROM cashier_shifts WHERE id='+next.close.shiftId)).toBe('0|t|t');
 const detail=await s.read<Record<string,number>>(newShift);
 expect((await list()).find(row=>row.id===next.close.shiftId)).toMatchObject({
   status:'CLOSED',expectedCashAmount:0,cashIncomeAmount:0,cashRefundAmount:0,
   countedCashAmount:null,varianceAmount:null,
   transferIncomeAmount:detail.transferIncomeAmount,transferRefundAmount:detail.transferRefundAmount,
   totalIncomeAmount:detail.totalIncomeAmount,totalRefundAmount:detail.totalRefundAmount,netAmount:detail.netAmount});
 expect(await s.close()).toMatchObject({grossPaidAmount:s.paid,completedRefundAmount:37000,netPaidAmount:s.paid-37000});
 expect(sql("SELECT count(*) FROM cash_movements WHERE direction='OUT' AND reservation_id="+s.booking.id)).toBe('0');
 expect(sql("SELECT count(*) FROM payment_refunds r JOIN financial_journal_entries e ON e.refund_id=r.id "+
   "WHERE r.reservation_id="+s.booking.id+" AND r.cash_claim_shift_id IS NULL AND r.cash_source='OFF_SHIFT' "+
   "AND r.actual_refund_amount=37000 AND r.cash_claim_user_id<>"+user+" AND e.total_credit=37000 AND e.total_debit=37000")).toBe('1');
 expect(sql("SELECT count(*) FROM reservation_audit_logs WHERE target_type='PAYMENT_REFUND' AND reservation_id="+s.booking.id+" AND actor_user_id="+user)).toMatch(/^[1-9]\d*$/);
 console.log('inactive',blocked,'one manager refund outside shifts, both drawers preserved',s.booking.id);
});
