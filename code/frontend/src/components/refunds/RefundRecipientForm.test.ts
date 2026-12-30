import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import RefundRecipientForm, { savedRecipientFields } from "./RefundRecipientForm";
import type { CustomerRefund } from "./RefundProgressCard";

vi.mock("@/components/forms/BankAccountFields", () => ({ default: () => null }));
vi.mock("@/components/i18n/LanguageProvider", () => ({
  useLanguage: () => ({localize: (vi: string) => vi}),
}));

it("labels each destination separately for two equal refunds on one reservation", () => {
  const refunds: CustomerRefund[] = ["A", "B"].map(refundId => ({
    refundId, refundCode: "RF-" + refundId, amount: 100000,
    channel: "MANUAL_BANK_TRANSFER", status: "AWAITING_CUSTOMER_INFO",
  }));
  const html = renderToStaticMarkup(createElement(RefundRecipientForm, {
    reservationId: 1, route: "MANUAL_BANK_TRANSFER", refunds,
  }));
  const labels = Array.from(html.matchAll(/<form[^>]*aria-labelledby="([^"]+)"/g), m => m[1]);
  expect(labels).toHaveLength(2);
  expect(new Set(labels).size).toBe(2);
  for (const id of labels) expect(html).toContain('id="' + id + '"');
});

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
