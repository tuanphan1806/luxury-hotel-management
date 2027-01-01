"use client";

import { useEffect, useRef, useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorMessage, getApiErrorStatus } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import {
  formatVND, previewCheckoutAdjustment, type CheckoutAdjustment, type CheckoutAmounts,
} from "@/lib/checkout-reconciliation";

type Bill = CheckoutAmounts & {
  reservationId: number;
  reservationVersion?: number;
  paymentRevision?: string;
  refundPending: boolean;
};

type Props = {
  kind: CheckoutAdjustment;
  code: string;
  bill: Bill;
  operator: string | null;
  busy: boolean;
  setBusy: (value: boolean) => void;
  close: () => void;
  refresh: () => Promise<void>;
  saved: () => Promise<void>;
};

export default function CheckoutAdjustmentModal({ kind, code, bill, operator, busy, setBusy, close, refresh, saved }: Props) {
  const { localize: t } = useLanguage();
  const discount = kind === "discount";
  // Keep the quote the operator reviewed even if the group statement refreshes behind this dialog.
  const [quote] = useState(bill);
  const [actor] = useState(operator);
  const previous = discount ? quote.discountAmount ?? 0 : quote.checkoutAdditionalFee ?? 0;
  const maximum = quote.maxDiscountAmount ?? quote.totalAmount + previous;
  const [input, setInput] = useState(discount && !previous ? "" : String(previous));
  const [reasonCode, setReasonCode] = useState(discount ? "AT_COUNTER" : "LATE_SERVICE_CHARGE");
  const [note, setNote] = useState("");
  const [error, setError] = useState("");
  const [stale, setStale] = useState(false);
  const sending = useRef(false);
  // A single-room checkout has no group folio listener. Re-read the statement on
  // return to the desk, while retaining the quote and unsaved input in this dialog.
  useEffect(() => {
    const update = () => {
      if (!busy && !sending.current && !document.hidden && actor === operator) void refresh();
    };
    window.addEventListener("focus", update);
    return () => window.removeEventListener("focus", update);
  }, [actor, busy, operator, refresh]);

  // Preview the current balance without changing the revision or amount the operator reviewed.
  const preview = previewCheckoutAdjustment(kind, discount ? quote : bill, input);
  const validation = preview.error === "overflow"
    ? t("Tổng sau điều chỉnh không được vượt 9.999.999.999 ₫.", "Adjusted total cannot exceed 9,999,999,999 VND.")
    : preview.error === "limit"
    ? discount
      ? t(`Chỉ được giảm tối đa ${formatVND(maximum)}.`, `The maximum discount is ${formatVND(maximum)}.`)
      : t("Hãy giảm mức giảm giá trước khi bớt phụ phí.", "Reduce the discount before lowering the fee.")
    : preview.error && input ? t("Nhập số tiền nguyên, không âm.", "Enter a non-negative whole VND amount.") : "";
  const changed = operator !== actor || bill.reservationId !== quote.reservationId
    || bill.reservationVersion !== quote.reservationVersion || bill.paymentRevision !== quote.paymentRevision
    || bill.totalAmount !== quote.totalAmount || bill.paidAmount !== quote.paidAmount
    || (bill.privateSurplus ?? 0) !== (quote.privateSurplus ?? 0)
    || (bill.checkoutAdditionalFee ?? 0) !== (quote.checkoutAdditionalFee ?? 0);
  const unavailable = stale || changed || !actor || !quote.paymentRevision || quote.reservationVersion == null;
  const message = unavailable
    ? t("Thông tin đối soát đã thay đổi. Hãy đóng cửa sổ và đối soát lại.", "The statement changed. Close this dialog and refresh the balance.")
    : validation || error;

  const save = async () => {
    if (sending.current || busy || unavailable || preview.error) return;
    if (!discount && !note.trim()) {
      setError(t("Vui lòng ghi chú điều chỉnh phụ phí.", "Enter the reason for this fee."));
      return;
    }
    const reason = note.trim();
    const payload = discount ? {
      discountAmount: preview.amount, expectedTotalAmount: quote.totalAmount,
      reservationVersion: quote.reservationVersion, paymentRevision: quote.paymentRevision, reasonCode, reason,
    } : {
      additionalFee: preview.amount, expectedAdditionalFee: previous, expectedTotalAmount: quote.totalAmount,
      reservationVersion: quote.reservationVersion, paymentRevision: quote.paymentRevision, reasonCode, reason,
    };
    sending.current = true;
    setBusy(true);
    setError("");
    try {
      // A retry must identify the exact command, without storing the free-text note in session storage.
      const digest = await crypto.subtle?.digest("SHA-256", new TextEncoder().encode(JSON.stringify(payload)));
      const command = digest ? Array.from(new Uint8Array(digest)).join("-")
        : [preview.amount, reasonCode, quote.paymentRevision].join(":");
      const scope = [actor, quote.reservationId, kind, quote.reservationVersion, command].join(":");
      await apiClient.patch(`/api/reservations/check-out/${quote.reservationId}/${discount ? "discount" : "additional-fee"}`,
        payload, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
      clearIdempotencyKey(scope);
      await saved();
    } catch (cause) {
      if (getApiErrorStatus(cause) === 409) {
        setStale(true);
        await refresh();
      }
      setError(getApiErrorMessage(cause, t("Không thể lưu điều chỉnh. Hãy kiểm tra lại đơn.", "Could not save. Review the reservation.")));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  };

  return (
    <ViewportModal open onClose={close} labelledBy="adjustment-title" busy={busy}
      panelClassName="max-w-lg" testId={discount ? "checkout-discount-modal" : "refund-fee-modal"}>
      <form className="flex min-h-0 flex-1 flex-col" onSubmit={event => { event.preventDefault(); void save(); }}>
        <header className="border-b border-[#0F2A43]/10 px-6 py-5">
          <p className={`text-xs font-bold uppercase tracking-[0.16em] ${discount ? "text-emerald-700" : "text-orange-700"}`}>
            {t("Đối soát trước trả phòng", "Pre-checkout reconciliation")}
          </p>
          <h2 id="adjustment-title" className="mt-1 text-xl font-bold text-[#0F2A43]">
            {discount ? t("Giảm giá cho đơn", "Reservation discount") : t("Thêm hoặc điều chỉnh phụ phí", "Add or adjust additional fee")}
          </h2>
          <p className="mt-1 text-sm text-[#596873]">{t("Đơn", "Reservation")} {code} · {t("Tổng hiện tại", "Current total")} {formatVND(bill.totalAmount)}</p>
          {!discount && changed && (
            <p className="mt-1 text-sm text-amber-900">
              {t("Phụ phí lúc mở", "Fee when opened")} {formatVND(previous)} · {t("Hiện tại", "Current fee")} {formatVND(bill.checkoutAdditionalFee ?? 0)}
            </p>
          )}
        </header>
        <div className="lux-scrollbar min-h-0 flex-1 space-y-5 overflow-y-auto px-6 py-5 text-sm font-semibold text-[#0F2A43]">
          <div>
            <label htmlFor="adjustment-amount">{discount ? t("Số tiền giảm", "Discount amount") : t("Tổng phụ phí áp dụng", "Total additional fee")} (VND)</label>
            <div className="relative mt-2">
              <span aria-hidden className={`pointer-events-none absolute left-4 top-1/2 -translate-y-1/2 text-xl font-bold ${discount ? "text-emerald-700" : "text-orange-700"}`}>{discount ? "−" : "+"}</span>
              <input id="adjustment-amount" data-modal-autofocus inputMode="numeric" autoComplete="off" placeholder="0" value={input}
                onFocus={event => event.target.select()} disabled={busy} aria-invalid={!!validation}
                onChange={event => { setInput(event.target.value); setError(""); }}
                aria-describedby={message ? "adjustment-help adjustment-error" : "adjustment-help"}
                className="min-h-11 w-full rounded-lg border border-[#0F2A43]/20 pl-10 pr-12 text-right text-lg font-bold tabular-nums outline-none focus:border-[#B8944F] focus:ring-2 focus:ring-[#B8944F]/25" />
              <span className="pointer-events-none absolute right-4 top-1/2 -translate-y-1/2 text-[#596873]">₫</span>
            </div>
            <p id="adjustment-help" className="mt-1.5 text-xs font-normal leading-5 text-[#596873]">
              {discount ? previous > 0
                ? t(`Đang giảm ${formatVND(previous)}. Nhập mức mới để thay thế hoặc 0 để bỏ giảm giá.`,
                  `Current discount ${formatVND(previous)}. Enter the replacement amount or 0 to remove it.`)
                : t(`Nhập số tiền cần trừ khỏi tổng đơn, tối đa ${formatVND(maximum)}.`, `Enter the amount to deduct, up to ${formatVND(maximum)}.`)
                : t("Nhập tổng phụ phí của đơn. Nhập 0 để bỏ phụ phí hiện tại.", "Enter the total fee or 0 to remove it.")}
            </p>
            {validation && <p id="adjustment-error" role="alert" className="mt-1 text-xs text-rose-700">{validation}</p>}
          </div>
          <label className="block">
            {t("Loại điều chỉnh", "Adjustment reason")}
            <select value={reasonCode} disabled={busy} onChange={event => { setReasonCode(event.target.value); setError(""); }}
              className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/20 bg-white px-3 outline-none focus:border-[#B8944F]">
              {discount ? <>
                <option value="AT_COUNTER">{t("Giảm giá tại quầy", "Front desk discount")}</option>
                <option value="LOYALTY">{t("Ưu đãi khách quen", "Loyalty discount")}</option>
                <option value="SERVICE_RECOVERY">{t("Bù đắp sự cố dịch vụ", "Service adjustment")}</option>
                <option value="CORRECTION">{t("Sửa mức giảm đã nhập", "Correct a discount")}</option>
                <option value="OTHER">{t("Lý do khác", "Other")}</option>
              </> : <>
                <option value="LATE_SERVICE_CHARGE">{t("Phụ phí dịch vụ phát sinh", "Additional service charge")}</option>
                <option value="DAMAGE_CHARGE">{t("Phí hư hỏng / thất lạc", "Damage or loss charge")}</option>
                <option value="CORRECT_WRONG_FEE">{t("Sửa phụ phí nhập sai", "Correct an incorrect fee")}</option>
                <option value="OTHER_DOCUMENTED_FEE">{t("Khoản phí khác có chứng từ", "Other documented fee")}</option>
              </>}
            </select>
          </label>
          <label className="block">
            {t("Ghi chú điều chỉnh", "Adjustment note")} {discount ? t("(không bắt buộc)", "(optional)") : "*"}
            <textarea rows={3} maxLength={500} value={note} disabled={busy} aria-required={!discount}
              onChange={event => { setNote(event.target.value); setError(""); }}
              placeholder={discount ? t("Lý do giảm giá cho khách", "Reason for discount") : t("Mô tả khoản phí, căn cứ và người xác nhận", "Describe the charge, evidence, and approver")}
              className="mt-2 block w-full resize-none rounded-lg border border-[#0F2A43]/20 px-3 py-2 font-normal outline-none focus:border-[#B8944F]" />
          </label>
          <div aria-live="polite" className="grid grid-cols-2 gap-3 rounded-xl bg-[#F1F0EA] p-4 font-bold tabular-nums">
            <div>
              <p className="mb-1 text-xs font-normal text-[#596873]">{discount ? t("Tổng sau giảm giá", "Discounted total") : t("Tổng sau phụ phí", "Total after fee")}</p>
              {preview.error ? "—" : formatVND(preview.total)}
            </div>
            <div className="text-right">
              <p className="mb-1 text-xs font-normal text-[#596873]">{t("Kết quả dự kiến", "Expected balance")}</p>
              {bill.refundPending ? t("Chờ xử lý khoản hoàn", "Pending refund review")
                : preview.error ? "—"
                : !preview.due && !preview.surplus ? t("Đã cân bằng", "Balanced")
                : <>
                  {preview.due > 0 && <span className="block text-rose-700">{t("Thu thêm", "Collect")} {formatVND(preview.due)}</span>}
                  {preview.surplus > 0 && <span className="block text-emerald-800">{t("Cần hoàn", "Refund due")} {formatVND(preview.surplus)}</span>}
                </>}
            </div>
          </div>
          {message && !validation && <p id="adjustment-error" role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 font-medium text-rose-700">{message}</p>}
        </div>
        <footer className="flex flex-col-reverse gap-3 border-t border-[#0F2A43]/10 px-6 py-4 sm:flex-row sm:justify-end">
          <button type="button" disabled={busy} onClick={close} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] hover:bg-[#F1F0EA] disabled:opacity-50">{t("Hủy", "Cancel")}</button>
          <button type="submit" disabled={busy || unavailable || !!preview.error || (discount && preview.amount === previous)}
            className="min-h-11 rounded-lg bg-[#0F2A43] px-5 text-sm font-bold text-white hover:bg-[#091E30] disabled:opacity-50">
            {busy ? t("Đang lưu...", "Saving...") : t("Lưu và đối soát lại", "Save and reconcile")}
          </button>
        </footer>
      </form>
    </ViewportModal>
  );
}
