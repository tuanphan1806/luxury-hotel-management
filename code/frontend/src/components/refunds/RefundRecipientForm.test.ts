import { expect, it } from "vitest";
import { savedRecipientFields } from "./RefundRecipientForm";
import type { CustomerRefund } from "./RefundProgressCard";

it("clears the correction request only for the refund whose account the customer saved", () => {
  const first: CustomerRefund = {
    refundId: "first", channel: "MANUAL_BANK_TRANSFER", status: "REQUESTED",
    waitingForRecipientCorrection: true, amount: 35000, bankSummary: "VCB · ****1234",
  };
  const second: CustomerRefund = { ...first, refundId: "second" };
  const result = savedRecipientFields([first, second], {
    refundId: "second", refundBankSummary: "TCB · ****5678", refundDestinationStatus: "SUBMITTED",
  });

  expect(result.refunds[0]).toBe(first);
  expect(result.refunds[1]).toMatchObject({ waitingForRecipientCorrection: false, bankSummary: "TCB · ****5678" });
  expect(second.waitingForRecipientCorrection).toBe(true);
});

it("reopens only the saved refund and leaves a bank transfer under review out of the customer tasks", () => {
  const paused: CustomerRefund = { refundId: "paused", channel: "MANUAL_BANK_TRANSFER",
    status: "AWAITING_CUSTOMER_INFO", recipientContactPaused: true, amount: 35000 };
  const review: CustomerRefund = { ...paused, refundId: "review", recipientContactPaused: false,
    recipientLocked: true, payoutReconciliationRequired: true };
  const result = savedRecipientFields([review, paused], { refundId: "paused", refundBankSummary: "VCB · ****1234" });
  expect(result.refunds[0]).toBe(review);
  expect(result.refunds[1]).toMatchObject({ recipientContactPaused: false, status: "REQUESTED" });
  expect(result.refundDestinationStatus).toBe("SUBMITTED");
});
