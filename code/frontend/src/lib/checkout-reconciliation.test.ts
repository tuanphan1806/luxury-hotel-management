import { describe, expect, it } from "vitest";
import { checkoutIssue, checkoutReason, formatVND } from "./checkout-reconciliation";

const vi = (value: string) => value;
const en = (_: string, value: string) => value;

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
