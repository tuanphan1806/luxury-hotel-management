import { describe, expect, it } from "vitest";
import { checkoutIssue, checkoutReason, formatVND, previewCheckoutAdjustment } from "./checkout-reconciliation";

const vi = (value: string) => value;
const en = (_: string, value: string) => value;

describe("checkout adjustments", () => {
  const bill = { totalAmount: 120_000, paidAmount: 40_000 };

  it("adds a fee and subtracts a fixed discount while keeping the payment", () => {
    expect(previewCheckoutAdjustment("fee", bill, "20000")).toMatchObject({ total: 140_000, due: 100_000 });
    expect(previewCheckoutAdjustment("discount", bill, "20.000")).toEqual({
      amount: 20_000, total: 100_000, due: 60_000, surplus: 0,
    });
  });

  it("replaces or clears a discount and preserves unrelated charges", () => {
    const reduced = { ...bill, totalAmount: 100_000, discountAmount: 20_000, checkoutAdditionalFee: 10_000 };
    expect(previewCheckoutAdjustment("discount", reduced, "30000")).toMatchObject({ total: 90_000 });
    expect(previewCheckoutAdjustment("discount", reduced, "0")).toMatchObject({ total: 120_000 });
    expect(previewCheckoutAdjustment("fee", reduced, "0")).toMatchObject({ total: 90_000 });
  });

  it("protects separate bills and distinguishes a balanced payment from a refund", () => {
    expect(previewCheckoutAdjustment("discount", { ...bill, maxDiscountAmount: 50_000 }, "50001")).toEqual({ error: "limit" });
    expect(previewCheckoutAdjustment("discount", bill, "80000")).toMatchObject({ due: 0, surplus: 0 });
    expect(previewCheckoutAdjustment("discount", bill, "120000")).toMatchObject({ total: 0, due: 0, surplus: 40_000 });
    expect(previewCheckoutAdjustment("discount", { ...bill, privateSurplus: 5_000 }, "80000"))
      .toMatchObject({ due: 5_000, surplus: 5_000 });
  });

  it("checks the entire bill after replacing the previous fee", () => {
    const priced = { totalAmount: 150_000, paidAmount: 0, checkoutAdditionalFee: 50_000 };
    expect(previewCheckoutAdjustment("fee", priced, "9999899999")).toMatchObject({ total: 9_999_999_999 });
    expect(previewCheckoutAdjustment("fee", priced, "9999900000")).toEqual({ error: "overflow" });
  });

  it.each(["", "-20000", "1.5", "2,5", "20k", "120001", "10000000000"])("rejects %s", value => {
    expect(previewCheckoutAdjustment("discount", bill, value)).toHaveProperty("error");
  });
});

describe("checkout reconciliation and archived request snapshots", () => {
  it.each([
    ["Reservation không ở trạng thái CHECKED_IN", "đang lưu trú", "checked in"],
    ["Còn dịch vụ đang REQUESTED hoặc CONFIRMED", "dịch vụ", "services"],
    ["Còn payment cuối đang PENDING", "chờ xác nhận", "awaiting confirmation"],
    ["Một phiếu từng căn đang thu tiền. Hãy xử lý phiếu trước khi quyết toán đoàn.", "phiếu từng căn", "room payment"],
  ])("localizes the full reason %s", (source, vn, english) => {
    expect(checkoutReason(source, vi)).toContain(vn);
    expect(checkoutReason(source, en)).toContain(english);
    expect(checkoutReason(source, vi)).not.toMatch(/CHECKED_IN|REQUESTED|CONFIRMED|PENDING/);
  });

  it.each([
    ["Còn thiếu 100000 VND", "Còn thiếu", "remains due"],
    ["Còn thừa 100000 VND cần hoàn", "tiền thừa", "excess"],
    ["Còn 100000 VND đang chờ hoàn tiền", "đang chờ hoàn tiền", "pending"],
    ["Còn 100000 VND nghĩa vụ hoàn chưa được tạo lại", "tạo lại", "Recreate"],
  ])("retains the exact amount and type of obligation in %s", (source, vn, english) => {
    expect(checkoutReason(source, vi)).toContain(vn);
    expect(checkoutReason(source, en)).toContain(english);
    for (const language of [vi, en]) {
      expect(checkoutReason(source, language)).toContain(formatVND(100000));
    }
  });

  it("distinguishes missing data from zero and preserves large historical values", () => {
    expect(formatVND(undefined)).toBe("-");
    expect(formatVND(null)).toBe("-");
    expect(formatVND(NaN)).toBe("-");
    expect(formatVND(0)).toMatch(/^0\s*₫$/);
    expect(checkoutReason("Còn thiếu 9007199254740993 VND", vi)).toMatch(/9\.007\.199\.254\.740\.993\s*₫/);
  });

  it("preserves unfamiliar and annotated evidence verbatim", () => {
    for (const note of ["Còn thiếu 12000 VND (đã điều chỉnh)", "Còn -1 VND đang chờ hoàn tiền", "Tạm dừng theo biên bản"]) {
      expect(checkoutReason(note, vi)).toBe(note);
      expect(checkoutReason(note, en)).toBe(note);
    }
    expect(checkoutIssue("LEDGER_DATA_INCONSISTENCY", vi)).toContain("sổ kế toán");
    expect(checkoutIssue("UNKNOWN_REASON", en)).toBe("UNKNOWN_REASON");
  });
});
