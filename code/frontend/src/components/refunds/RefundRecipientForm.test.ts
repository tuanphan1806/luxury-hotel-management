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
