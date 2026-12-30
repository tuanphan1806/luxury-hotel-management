"use client";

import { useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { formatVND } from "@/lib/checkout-reconciliation";

export type Tender = { method: "CASH" | "SEPAY"; operator: string; shiftId?: number };

export default function CheckoutTenderDialog({ tender, due, paid, pending, busy, selectedCredit = 0, scopeLabel, context, preview, disableSubmit, onCancel, onConfirm }: {
  tender: Tender; due: number; paid: number; pending?: number; busy: boolean;
  context?: React.ReactNode; preview?: (amount: number) => React.ReactNode; disableSubmit?: boolean;
  selectedCredit?: number; scopeLabel?: string;
  onCancel: () => void; onConfirm: (amount: number) => void;
}) {
  const { localize } = useLanguage();
  const cash = tender.method === "CASH";
  const [input, setInput] = useState(() => pending ? String(pending) : due > 0 ? String(due) : "");
  const amount = /^[0-9]+$/.test(input) ? Number(input) : 0;
  const limit = 9_999_999_999 - paid;
  const valid = Number.isSafeInteger(amount) && amount > 0 && amount <= limit;
  // A larger private receipt releases the room's unused share first.
  const released = Math.min(selectedCredit, Math.max(0, amount - due));
  const after = due - amount + released;
  const label = cash ? localize("Xác nhận đã thu", "Confirm receipt of")
    : pending ? localize("Mở lại QR", "Reopen QR") : localize("Tạo QR", "Create QR");
  const title = cash ? localize("Thu tiền mặt", "Collect cash") : localize("Thanh toán QR", "QR payment");

  return (
    <ViewportModal open onClose={onCancel} labelledBy="tender-title" busy={busy}
      panelClassName="max-w-md" zIndexClassName="z-[95]" testId="whole-stay-tender">
      <div className="min-h-0 overflow-y-auto p-5 text-[#0F2A43] sm:p-6">
        <div className="flex items-center justify-between gap-3">
          <h2 id="tender-title" className="text-xl font-bold">{title}</h2>
          <button type="button" disabled={busy} onClick={onCancel} aria-label={localize("Đóng", "Close")}
            className="h-10 w-10 rounded-full bg-[#F1F0EA] text-xl">×</button>
        </div>
        {context}
        <p className="mt-3 flex flex-wrap justify-between gap-1 rounded-xl bg-[#F1F0EA] p-3 text-sm">
          {due > 0 ? localize("Còn phải thu", "Outstanding") : due < 0
            ? localize("Khách đã trả trước dư", "Guest credit") : localize("Đã thanh toán đủ", "Paid in full")}
          <b className="tabular-nums">{formatVND(Math.abs(due))}</b>
        </p>
        <label className="mt-5 block text-sm font-bold" htmlFor="whole-amount">
          {localize("Số tiền muốn thu", "Amount to collect")}
        </label>
        <div className="mt-2 flex items-center gap-2 rounded-xl border border-slate-400 px-3 focus-within:ring-2 focus-within:ring-[#80632F]">
          <input id="whole-amount" type="text" inputMode="numeric" autoComplete="off" value={input}
            aria-invalid={!!input && !valid} aria-describedby="tender-result" readOnly={!!pending} disabled={busy}
            onChange={e => setInput(e.target.value)} onFocus={e => e.target.select()}
            className="min-w-0 flex-1 bg-transparent py-3 text-xl font-bold tabular-nums outline-none" />
          <span>₫</span>
        </div>
        {due > 0 && !pending && <div className="mt-2 grid grid-cols-2 gap-2">
          {[50, 100].map(rate => (
            <button type="button" key={rate} disabled={busy} aria-label={rate + "%"}
              onClick={() => setInput(String(rate === 50 ? Math.ceil(due / 2) : due))}
              className="min-h-11 rounded-lg border border-[#80632F] text-sm font-bold hover:bg-[#F0EADF]">
              {rate}% <span className="block tabular-nums">{formatVND(rate === 50 ? Math.ceil(due / 2) : due)}</span>
            </button>
          ))}
        </div>}
        <p id="tender-result" aria-live="polite" className="mt-4 rounded-lg bg-sky-50 p-3 text-sm font-semibold leading-6 text-sky-950">
          {!valid ? localize("Nhập số nguyên dương đến", "Enter a positive integer up to") + " " + formatVND(limit)
            : after > 0 ? localize("Còn phải thu sau lần này", "Remaining after payment") + " " + formatVND(after)
            : after === 0 ? localize("Sau lần này, khách đã thanh toán đủ", "This pays the balance in full")
            : localize("Khách sẽ trả trước dư", "Guest credit after payment") + " " + formatVND(-after)
              + localize(". Khoản này được trừ vào chi phí phát sinh và đối soát khi trả phòng.",
                ". Applied to new charges and settled at checkout.")}
        </p>
        {valid && preview?.(amount)}
        <p className="mt-2 text-xs leading-5 text-slate-600">{cash
          ? localize("Chỉ ghi số tiền giữ lại sau khi trả tiền thối.", "Exclude any change returned to the guest.")
          : localize("Chỉ ghi nhận khi ngân hàng xác nhận tiền vào.", "Recorded upon bank confirmation.")}</p>
        <div className="sticky bottom-0 mt-5 flex flex-wrap gap-2 bg-white py-1">
          <button type="button" disabled={busy} onClick={onCancel}
            className="min-h-11 rounded-lg border border-slate-400 px-4 text-sm font-semibold">{localize("Hủy", "Cancel")}</button>
          <button type="button" disabled={busy || !valid || !!disableSubmit} onClick={() => onConfirm(amount)}
            className="min-h-11 flex-1 rounded-lg bg-[#0F2A43] px-3 py-2 text-sm font-bold text-white disabled:bg-slate-500">
            {label}{valid && " " + formatVND(amount)}{scopeLabel && " · " + scopeLabel}
          </button>
        </div>
      </div>
    </ViewportModal>
  );
}
