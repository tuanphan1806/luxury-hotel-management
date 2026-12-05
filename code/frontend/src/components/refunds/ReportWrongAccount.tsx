"use client";

import { useState } from "react";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import type { CorrectionEmail } from "./CorrectionEmailStatus";

type Result = { mailNeedsAttention: boolean; refundVersion: number; correctionEmail?: CorrectionEmail | null };
type Props = { bookingId: number; refundId: string; version: number; needsEvidence: boolean; label?: string; disabled?: boolean;
  onRequested: (result: Result) => void; onUnknown?: () => Promise<void> };

export default function ReportWrongAccount({ bookingId, refundId, version, needsEvidence, label, disabled, onRequested, onUnknown }: Props) {
  const { localize } = useLanguage();
  const [open, setOpen] = useState(false);
  const [confirmed, setConfirmed] = useState(false);
  const [note, setNote] = useState("");
  const [submitting, setBusy] = useState(false);
  const busy = submitting || disabled;
  const [error, setError] = useState("");
  const button = "min-h-11 rounded-lg border border-[#0F2A43]/30 px-3 font-bold disabled:opacity-50";
  async function request() {
    if (!confirmed || busy) return;
    setBusy(true); setError("");
    try {
      const response = await apiClient.post<Result>(`/api/reservation-operations/${bookingId}/refunds/${refundId}/recipient-correction`,
        { version, confirmedUnpaid: confirmed, note: note.trim() });
      onRequested(response.data);
    } catch (cause) {
      setError(getApiErrorMessage(cause, localize("Chưa gửi được yêu cầu. Hãy kiểm tra lại khoản hoàn.", "Could not request a correction. Check the refund.")));
    } finally { setBusy(false); }
  }
  const unknown = onUnknown && <button className={button} type="button" disabled={busy} onClick={async () => {
    setBusy(true); try { await onUnknown(); setOpen(false); } finally { setBusy(false); }
  }}>{localize("Đã gửi lệnh hoặc chưa chắc", "Transfer submitted or unsure")}</button>;
  if (!open) return <div className="mt-3 flex flex-wrap gap-2">
    <button type="button" disabled={busy} className={button} onClick={() => setOpen(true)}>{label || localize("Báo sai tài khoản", "Report incorrect account")}</button>
    {unknown}
  </div>;
  return <section className="mt-3 space-y-3 rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm">
    <h4 className="font-bold">{localize("Bạn đã chuyển tiền chưa?", "Have you transferred the money?")}</h4>
    <label className="flex min-h-11 items-center gap-2"><input type="checkbox" checked={confirmed} disabled={busy}
      onChange={e => setConfirmed(e.target.checked)}/>{localize("Đã kiểm tra ngân hàng. Tiền chưa bị trừ và không có lệnh chuyển đang chờ.", "I checked the bank. No money was debited and no transfer is pending.")}</label>
    {needsEvidence && <label className="block font-semibold">{localize("Ngân hàng báo gì?", "What did the bank report?")}
      <textarea className="mt-1 block w-full rounded-lg border p-2" maxLength={500} value={note} disabled={busy} onChange={e => setNote(e.target.value)}/></label>}
    <p>{localize("Nếu tiền đã bị trừ hoặc chưa rõ kết quả, hãy chờ ngân hàng xác nhận.", "If debited or unsure, wait for bank confirmation.")}</p>
    <div className="flex flex-wrap gap-2">
      <button className={button} type="button" disabled={busy || !confirmed || (needsEvidence && !note.trim())} onClick={() => void request()}>
        {localize("Cho khách sửa và gửi email", "Let customer edit and send email")}</button>
      {unknown}
      <button type="button" className={button} disabled={busy} onClick={() => {setOpen(false); setConfirmed(false); setNote(""); setError("");}}>
        {localize("Quay lại", "Back")}</button>
    </div>
    {error && <p role="alert" className="text-rose-800">{error}</p>}
  </section>;
}
