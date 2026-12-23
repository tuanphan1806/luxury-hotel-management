import { describe, expect, it } from "vitest";
import { cancellationCheck, type RecipientDraft } from "./cancellation-payee";

const item = { refundId: "A", transactionId: "one", amount: 500000, refundVersion: 0,
  receiptPayerKey: "deposit:A", verificationRequired: true, cancellationReceipt: { linked: true } };
const draft: RecipientDraft = { key:"A/0", payer:"Bình", basis:"BANK_RECORD", proxy:true,
  receiver:"Cường", mandate:"Sổ ủy quyền 21/12 mục 3" };
describe("cancellation recipient on the current receipt", () => {
  it("does not add steps to other refunds or the verified original payer", () => {
    expect(cancellationCheck({ ...item, cancellationReceipt: undefined }, draft, false).verification).toBeUndefined();
    const ready = cancellationCheck({ ...item, verifiedReceiver:"Bình",verificationRequired:false,
      cancellationReceipt:{ linked:true, payer:"Bình", holder:"Bình", receiver:"Bình" } }, null, false);
    expect(ready.ready).toBe(true);
    expect(ready.verification).toBeUndefined();
    expect(ready.proxy).toBe(false);
  });
  it("requires source evidence before delegation and discards provisional fields on switching back", () => {
    const missing = cancellationCheck(item,{...draft, basis:""},true);
    expect(missing.ready || missing.proxy).toBe(false);
    expect(cancellationCheck(item,draft,true).verification?.receiver).toBe("Cường");
    const own = cancellationCheck(item,{...draft,proxy:false},true);
    expect(own.verification?.receiver).toBe("Bình");
    expect(JSON.stringify(own.verification)).not.toMatch(/Cường|quyền/);
    expect(cancellationCheck(item,{...draft, mandate:"Bình nói được"},true).ready).toBe(false);
  });
  it("does not reuse input across different refunds, versions, operators or completed records", () => {
    for (const changed of [{refundId:"B"},{refundVersion:1},{cancellationReceipt:{linked:true,paid:true}}])
      expect(cancellationCheck({...item,...changed},draft,true).verification).toBeUndefined();
    expect(cancellationCheck(item,draft,false).ready).toBe(false);
  });
  it("never treats the previous direct recipient as an untyped delegate", () => {
    const ready = { ...item, verifiedReceiver:"Bình",verificationRequired:false,
      cancellationReceipt:{ linked:true, payer:"Bình", holder:"Bình", receiver:"Bình", method:"BANK_RECORD" } };
    expect(cancellationCheck(ready,{...draft,receiver:undefined},true).ready).toBe(false);
  });
  it("rechecks only the destination under a current agreement", () => {
    const qr = { ...item,accountHolderName:"Cường",accountNumber:"000054321",cancellationReceipt:{
      linked:true,payer:"Bình",method:"BANK_RECORD",holder:"Cường",mandate:"Thỏa thuận 21/12 mục 4" } };
    const checked=cancellationCheck(qr,null,true,true);
    expect(checked.verification?.mandate).toBe(qr.cancellationReceipt.mandate);
    expect(cancellationCheck({...qr,accountHolderName:"Bình"},null,true,true).ready).toBe(false);
  });
  it("requires a new mandate when the destination holder differs and supports optional Vietnam expiry", () => {
    const previous = { ...item,accountHolderName:"An",accountNumber:"000054321",cancellationReceipt:{
      linked:true,payer:"Bình",method:"BANK_RECORD",holder:"Bình",receiver:"Cường",proxy:true,mandate:draft.mandate } };
    const next = cancellationCheck(previous,null,true,true);
    expect(next.ready).toBe(false);
    expect(next.proxy).toBe(false);
    const timed = cancellationCheck(item,{...draft,mandate:draft.mandate+" đến 31/12/2099 18:00"},true);
    expect(timed.verification?.expires).toBe("2099-12-31T11:00:00.000Z");
    expect(timed.verification?.mandate).toBe(draft.mandate);
    expect(cancellationCheck(item,{...draft,mandate:draft.mandate+" đến 31/02/2099 18:00"},true).ready).toBe(false);
  });
  it("distinguishes a delegation agreement from an explicit transfer of rights", () => {
    const agreed = { ...draft, mandate:"Thỏa thuận 21/12 mục 4" };
    expect(cancellationCheck(item,agreed,true).verification?.receiverKey).toBe("DELEGATE");
    expect(cancellationCheck(item,{...agreed, transferRight:true},true).verification?.receiverKey).toBe("HOLDER");
    expect(cancellationCheck(item,{...draft, transferRight:true},true).ready).toBe(false);
    const current = { ...item,accountHolderName:"Cường",cancellationReceipt:{
      linked:true, payer:"Bình",holder:"Cường",receiver:"Cường",method:"BANK_RECORD",mandate:agreed.mandate } };
    expect(cancellationCheck(current,null,true,true).verification?.receiverKey).toBe("HOLDER");
  });
  it("keeps an unclassified legacy agreement pending until the manager selects its actual role", () => {
    const receipt = {linked:true, payer:"Bình", receiver:"Cường", method:"BANK_RECORD",
      roleUnconfirmed:true, mandate:"Thỏa thuận 21/12 mục 4"};
    for(const bank of [false,true]) {
      const old = {...item, accountHolderName:"Cường", cancellationReceipt: receipt};
      expect(cancellationCheck(old,null,true,bank).ready).toBe(false);
      for (const legacyRole of ["DELEGATE","HOLDER"] as const) {
        const choice = {key:"A/0",legacyRole};
        expect(cancellationCheck(old,choice,false,bank).ready).toBe(false);
        const v = cancellationCheck(old,choice,true,bank).verification;
        expect(v?.receiverKey).toBe("CONFIRM_"+legacyRole);
        expect(v?.receiver).toBe(receipt.receiver);
        expect(v?.mandate).toBe(receipt.mandate);
        expect(cancellationCheck({...old,refundVersion:1},choice,true,bank).ready).toBe(false);
        expect(cancellationCheck({...old,accountHolderName:"An"},choice,true,true).ready).toBe(false);
        expect(cancellationCheck({...old,payoutStartedAt:"ongoing"},choice,true,bank).ready).toBe(false);
        expect(cancellationCheck({...old,cancellationReceipt:{...receipt,paid:true}},choice,true,bank).ready).toBe(false);
      }
    }
  });
  it("retains leading zeros and the reviewed destination, and requires mandate for a different holder", () => {
    const qr = {...item, accountNumber:"00001234",bankCode:"NCB",bankName:"NCB",accountHolderName:"Cường"};
    expect(cancellationCheck(qr,{...draft,proxy:false},true,true).ready).toBe(false);
    const other = cancellationCheck(qr,draft,true,true);
    expect(other.verification?.account?.accountNumber).toBe("00001234");
    expect(other.verification?.receiver).toBe("Cường");
  });
});
