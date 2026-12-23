import { describe, it, expect } from "vitest";
import { debitDecision, singleDebit, keepReviewOpen, reviewOnTicket, type Movement, type BankDebitReview } from "./debit-review";

const first: Movement = { id:"one", version:4, amount:500000, eligible:true };
const other = { ...first, id:"two" };
describe("cancellation QR review", () => {
  it("keeps the normal verification path for a later transfer without a bank event", () => {
    const row = { refundChannel:"MANUAL_BANK_TRANSFER", debitHistory:true, status:"REQUESTED" };
    expect(reviewOnTicket(row)).toBeFalsy();
    expect(reviewOnTicket({...row,status:"FAILED"})).toBe(true);
    expect(reviewOnTicket({...row,debitReviewRequired:true})).toBe(true);
    expect(reviewOnTicket({...row,refundChannel:"CASH_AT_COUNTER",status:"FAILED"})).toBeFalsy();
  });
  it("applies a wrong destination only to the exact movement even for repeated references", () => {
    const old = {...first,reference:"REF-100",wrongDestination:true};
    expect(debitDecision(old,"BANK_DELAY","FINAL-402")).toBeNull();
    expect(debitDecision({...other,reference:old.reference},"BANK_DELAY","FINAL-402")?.eventId).toBe("two");
    expect(debitDecision(old,"RETURNED","FINAL-403")?.eventId).toBe("one");
  });
  it("keeps a verified unpaid refund open across refresh until the operator acts", () => {
    const next: BankDebitReview = { snapshot:"v10", reopenAllowed:true, unclassified:false, pendingAmount:500000,
      unallocated:0, debits:[],credits:[],history:[], wrongDestination:false };
    expect(keepReviewOpen(next,"v10")).toBe(true);
    expect(keepReviewOpen({...next,reopenAllowed:false,unclassified:true},"v10")).toBe(true);
    expect(keepReviewOpen({...next,reopenAllowed:false},"v9")).toBe(true);
    expect(keepReviewOpen(undefined,"v9")).toBe(false);
    expect(keepReviewOpen({...next,reopenAllowed:false},"v10")).toBe(false);
  });
  it("requires an explicit transaction whenever more than one debit is open", () => {
    expect(singleDebit([])).toBe("");
    expect(singleDebit([first,other])).toBe("");
    expect(singleDebit([first])).toBe("one");
  });
  it("does not infer a bank answer from a reference, amount or words", () => {
    expect(debitDecision(first,"","BANK-256")).toBeNull();
    expect(debitDecision(first,"BANK_DELAY","Đã gửi tra soát")).toBeNull();
    expect(debitDecision(first,"PENDING","Chuyển nhầm người")).toMatchObject({ finding:"PENDING", confirmation:null });
    expect(debitDecision(first,"WRONG_DESTINATION","BANK-320")).toMatchObject({confirmation:"VERIFIED_MISDIRECTED"});
  });
  it("keeps unavailable and unbalanced cases on hold", () => {
    expect(debitDecision(undefined,"BANK_DELAY","BANK-200")).toBeNull();
    expect(debitDecision({...first,eligible:false},"BANK_DELAY","BANK-200")).toBeNull();
    expect(debitDecision(first,"NOT_DEBITED","BANK-325")).toMatchObject({confirmation:"REJECTED_NO_LATE_DEBIT"});
    expect(debitDecision(first,"RETURNED","BANK-327")).toMatchObject({confirmation:"RETURN_FINAL_NO_LATE_DEBIT"});
    expect(debitDecision(first,"BANK_DELAY","BANK-328")).toMatchObject({eventId:"one",eventVersion:4,confirmation:"ORIGINAL_PAYMENT_AND_DESTINATION"});
  });
});
