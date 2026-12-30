"use client";

import Link from "next/link";
import { useEffect, useState } from "react";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import type { CancellationBooking } from "./CancellationOperationsModal";

type Operation = "OPEN_CANCELLATION" | "UNDO_NO_SHOW" | "UNDO_CONFIRMATION" | "VIEW_ONLY";
type Preview = {
  operation: Operation; reservationId: number; reservationCode: string; status: string; version: number;
  netPaid: number; totalAccepted?: number; rooms: number; cancellationId?: number; blocker?: string;
  result?: { auditId: number; actor: string; time: string; reason: string; status: string };
};
const statuses: Record<string, string> = { CONFIRMED: "Đã xác nhận", DRAFT: "Chờ xác nhận", NO_SHOW: "Khách không đến",
  CANCELLED: "Đã hủy", CHECKED_IN: "Đã nhận phòng", CHECKED_OUT: "Đã trả phòng", CANCELLATION_PENDING: "Chờ duyệt hủy",
  PAYMENT_PENDING: "Chờ thanh toán" };
const titles = { OPEN_CANCELLATION: "Mở hồ sơ hủy", UNDO_NO_SHOW: "Gỡ dấu Khách không đến",
  UNDO_CONFIRMATION: "Đưa về chờ xác nhận", VIEW_ONLY: "Xem đơn" };
const button = "min-h-11 rounded-lg bg-[#0F2A43] px-4 font-semibold text-white disabled:opacity-50";

export default function AuditReservationCorrection({ auditId, onOpen, onChanged }: {
  auditId: number; onOpen: (booking: CancellationBooking, cancellationId: number) => void; onChanged: () => Promise<void>;
}) {
  const url = "/api/admin/audit-logs/" + auditId + "/reservation-correction";
  const [preview, setPreview] = useState<Preview>();
  const [reason, setReason] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    apiClient.get<{ data: Preview }>(url, { signal: controller.signal }).then(r => setPreview(r.data.data))
      .catch(e => { if (!controller.signal.aborted) setError(getApiErrorMessage(e, "Không tải được tình trạng đơn.")); });
    return () => controller.abort();
  }, [url]);

  async function submit() {
    if (!preview || busy || preview.blocker || preview.result) return;
    setBusy(true);
    setError("");
    try {
      if (preview.operation === "OPEN_CANCELLATION" && preview.cancellationId != null) {
        const booking = await apiClient.get<{ data: CancellationBooking }>("/api/reservations/" + preview.reservationId);
        onOpen(booking.data.data, preview.cancellationId);
      } else {
        const updated = await apiClient.post<{ data: Preview }>(url, { expectedVersion: preview.version, reason: reason.trim() });
        setPreview(updated.data.data);
        await onChanged();
      }
    } catch (cause) {
      setError(getApiErrorMessage(cause, "Chưa lưu được. Hãy kiểm tra lại tình trạng đơn."));
      try { setPreview((await apiClient.get<{ data: Preview }>(url)).data.data); } catch { /* Keep the original failure visible. */ }
    } finally { setBusy(false); }
  }

  if (!preview) return <p role="status" className="mt-4 text-sm">{error || "Đang kiểm tra tình trạng đơn…"}</p>;
  const openFile = preview.operation === "OPEN_CANCELLATION";
  const result = preview.result;
  return <div className="mt-5 space-y-3 rounded-xl border border-[#0F2A43]/15 p-4 text-sm text-[#0F2A43]">
    <p className="font-semibold">{result ? "Đã sửa" : (statuses[preview.status] || preview.status)}</p>
    {result ? <div role="status">
      <p>{result.actor} · {new Date(result.time).toLocaleString("vi-VN")} · {statuses[result.status] || result.status}</p>
      <p className="break-words">Lý do: {result.reason}</p>
    </div> : <>
      {preview.operation !== "VIEW_ONLY" && <div>
        <p>{preview.rooms} phòng trong đơn</p>
        {openFile && preview.totalAccepted != null && <p>Đã thu cho đơn: {preview.totalAccepted.toLocaleString("vi-VN")} đ</p>}
        <p>Tiền đang tính vào đơn: {preview.netPaid.toLocaleString("vi-VN")} đ</p>
      </div>}
      {preview.blocker ? <p role="status">{preview.blocker}</p> : <>
        {!openFile && <><p>{preview.operation === "UNDO_NO_SHOW"
          ? "Đơn sẽ về Đã xác nhận. Lễ tân có thể tiếp tục nhận phòng."
          : "Đơn sẽ về Chờ xác nhận. Khách vẫn giữ số phòng và số tiền đã thanh toán."}</p>
          <label className="block font-semibold">Lý do sửa
            <textarea maxLength={500} rows={2} value={reason} disabled={busy} onChange={e => setReason(e.target.value)}
              className="mt-1 block w-full rounded-lg border border-[#0F2A43]/25 p-2 font-normal" />
          </label></>}
        <button type="button" className={button} disabled={busy || (!openFile && !reason.trim())} onClick={() => void submit()}>
          {busy ? "Đang xử lý…" : titles[preview.operation]}
        </button>
      </>}
    </>}
    {error && <p role="alert" className="text-red-700">{error}</p>}
    {(preview.blocker || result) && <Link className="inline-block py-2 font-semibold underline"
      href={"/dashboard/reservations?reservationCode=" + encodeURIComponent(preview.reservationCode)}>Xem đơn {preview.reservationCode}</Link>}
  </div>;
}
