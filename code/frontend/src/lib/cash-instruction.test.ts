import { describe, expect, it } from "vitest";
import { activeInstruction, canStartFromQueue, sameReview } from "./cash-instruction";

const authorized = { status: "REQUESTED", screenOwner: true, mine: true, mayHandOver: true };
describe("cash handover", () => {
  it("shows the permit only at the assigned screen", () => {
    expect(activeInstruction(authorized)).toBe(true);
    expect(activeInstruction({ ...authorized, screenOwner:false })).toBe(false);
    expect(activeInstruction({ ...authorized, mine:false })).toBe(false);
  });
  it("requires fresh authority even while responsibility remains", () => {
    expect(activeInstruction({ ...authorized, validUntil: new Date(1).toISOString() }, 1)).toBe(false);
    for (const change of [{status:"SUCCEEDED"},{mayHandOver:false},{reportedCash:true},
        {verificationRequired:true},{payoutReconciliationRequired:true},{cashBlock:"Reconcile"}]) {
      expect(activeInstruction({...authorized, ...change})).toBe(false);
    }
  });
});

it("drops a stop attestation on the next version or different drawer",()=>{
  const row={refundId:"r",refundVersion:1,cashDrawer:4,proposedDrawer:7,cashSource:"DRAWER"};
  expect(sameReview(row,{...row})).toBe(true);
  for(const diff of [{refundVersion:2},{cashDrawer:5},{proposedDrawer:9},{cashSource:"OFF_SHIFT"},{refundId:"another"}]){
    expect(sameReview(row,{...row,...diff})).toBe(false);
  }
});

it("keeps the explicit start step when reopening a cancellation from the queue", () => {
  expect(canStartFromQueue(false, {})).toBe(true);
  expect(canStartFromQueue(true, {})).toBe(false);
  expect(canStartFromQueue(false, { cancellationRefund: true })).toBe(false);
});
