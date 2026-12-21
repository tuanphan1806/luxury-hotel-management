"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import type { CustomerRefund } from "@/components/refunds/RefundProgressCard";
import { RefundAccountEye, SavedRefundAccounts } from "@/components/refunds/RefundAccountEye";
import ReportWrongAccount from "@/components/refunds/ReportWrongAccount";
import { refundTime } from "@/components/refunds/CorrectionEmailStatus";

export type CancellationBooking = {id: number; reservationCode: string; customerName?: string; status: string; checkIn: string; checkOut: string;
  paidAmount?: number; roomTypes?: {roomTypeName?: string; quantity: number}[]; refunds?: CustomerRefund[]};
type Delivery = {id: number; type: string; status: string; attempts: number; created: string; sent?: string; error?: string;
  canResend: boolean; resendAvailableAt: string | null; awaitingDeliveryResult: boolean};
type Details = {cancellationId?: number; previousStatus?: string; reason?: string; actor?: string; cancelledAt?: string;
  legacyPending: boolean; blocker?: string; totalPaid: number; notices: Delivery[]; noticesCheckedAt: string; payoutStatuses?: Record<string,string>;
  contactActions?: Record<string, { paused: boolean; version: number }>;
  restoration?: {id: number; status: string; reason: string; contactMethod: string; requestedBy: string; requestedAt: string; expiresAt: string; decisionReason?: string}};
const names: Record<string,string> = {
  REFUND_ACCOUNT_CORRECTION:"Yêu cầu khách sửa tài khoản",
  PENDING:"Chờ xử lý", PROCESSING:"Đang gửi", SENT:"Đã gửi", FAILED:"Gửi lỗi, chờ thử lại", PERMANENT_FAILURE:"Gửi thất bại",
  REVIEW_REQUIRED:"Cần kiểm tra", SUPERSEDED:"Đã dừng gửi", BOOKING_RESTORED:"Đính chính khôi phục", REFUND_ACCOUNT:"Yêu cầu tài khoản",
  REFUND_REMINDER:"Nhắc bổ sung tài khoản", REFUND_COMPLETED:"Xác nhận hoàn tiền", BOOKING_CANCELLED:"Thông báo hủy",
  EXPIRED:"Đã hết hạn", REFUND_ACCOUNT_ACCESS:"Liên kết quản lý tài khoản nhận hoàn", APPROVED:"Đã duyệt", REJECTED:"Đã từ chối", WITHDRAWN:"Đã rút", DRAFT:"Chờ xác nhận", CONFIRMED:"Đã xác nhận", CANCELLED:"Đã hủy",
};
const button = "min-h-11 rounded-lg border border-[#0F2A43]/25 px-4 text-sm font-bold text-[#0F2A43] disabled:opacity-50";
const field = "mt-1 block min-h-11 w-full rounded-lg border border-[#0F2A43]/25 p-2 font-normal";
const money = (n: number) => n.toLocaleString("vi-VN") + " đ";
const disbursed = (refund: CustomerRefund) => refund.disbursedAmount ?? (refund.status === "SUCCEEDED" ? refund.amount : 0);
const date = (s: string) => new Date(s).toLocaleString("vi-VN");

function nextNoticeCheck(detail: Details) {
  const checkedAt = Date.parse(detail.noticesCheckedAt);
  let delay = Infinity;
  for (const notice of detail.notices) {
    if (notice.awaitingDeliveryResult) delay = Math.min(delay, 30_000);
    else if (!notice.canResend && notice.resendAvailableAt)
      delay = Math.min(delay, Date.parse(notice.resendAvailableAt) - checkedAt);
  }
  return delay;
}

export default function CancellationOperationsModal({ booking, expectedCancellationId, admin, onClose, onChanged, bankTickets }:
  { booking: CancellationBooking; bankTickets?: Map<string,()=>void>; expectedCancellationId?: number; admin: boolean; onClose: () => void; onChanged: () => Promise<void> }) {
  const [detail, setDetail] = useState<Details>();
  const [reason, setReason] = useState("");
  const [reconciliation, setReconciliation] = useState("");
  const [contact, setContact] = useState("");
  const [pauseReasons, setPauseReasons] = useState<Record<string,string>>({});
  const [consent, setConsent] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState("");
  const [busy, setBusy] = useState(false);
  const [failedChecks, setFailedChecks] = useState(0);
  const latestCheck = useRef(0);
  const base = "/api/reservation-operations/" + booking.id;
  const refresh = useCallback(async (signal?: AbortSignal) => {
    const sequence = ++latestCheck.current;
    try {
      const { data } = await apiClient.get<Details>(base + "/cancellation", { signal });
      if (!signal?.aborted && sequence === latestCheck.current) {
        setDetail(data);
        setFailedChecks(0);
      }
    } catch (e) {
      if (!signal?.aborted && sequence === latestCheck.current) setFailedChecks(n => n + 1);
      throw e;
    }
  }, [base]);
  useEffect(() => {
    const controller = new AbortController();
    void refresh(controller.signal).catch(e => {
      if (!controller.signal.aborted) setError(getApiErrorMessage(e, "Không tải được hồ sơ."));
    });
    return () => controller.abort();
  }, [refresh]);
  useEffect(() => {
    if (!detail) return;
    const delay = failedChecks ? 10_000 : nextNoticeCheck(detail);
    if (!Number.isFinite(delay)) return;
    const controller = new AbortController();
    const timer = window.setTimeout(() => {
      void refresh(controller.signal).catch(() => undefined);
    }, Math.max(1, Math.min(delay, 2_147_483_647)));
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [detail, failedChecks, refresh]);
  const run = async (path: string, body: object, message: string, contactRefundId?: string) => {
    if (busy) return;
    setBusy(true); setError(""); setResult("");
    const scope = base + path + ":" + (detail?.cancellationId || 0) + ":" + (detail?.restoration?.id || 0);
    try {
      const response = await apiClient.post(base + path, body, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
      clearIdempotencyKey(scope);
      if (contactRefundId) {
        setPauseReasons(current => {
          const next = { ...current };
          delete next[contactRefundId];
          return next;
        });
      } else {
        setReason(""); setContact(""); setConsent(false);
      }
      setResult(response.data?.status === "EXPIRED" ? "Yêu cầu đã hết hạn. Hãy xác nhận lại với khách." : message);
      try {
        await refresh(); await onChanged();
      } catch (e) { setError(getApiErrorMessage(e, "Đã lưu. Hãy mở lại hồ sơ để xem trạng thái mới.")); }
    } catch (e) {
      setError(getApiErrorMessage(e, "Không thể lưu thao tác."));
      await Promise.allSettled(contactRefundId ? [refresh(), onChanged()] : [refresh()]);
    }
    finally { setBusy(false); }
  };
  const rr = detail?.restoration;
  const pending = rr?.status === "PENDING";
  const canRequest = Boolean(detail?.cancellationId && !detail.blocker && !pending);
  const outstanding = (booking.refunds || []).filter(r => r.status !== "SUCCEEDED" && r.status !== "CANCELLED");
  const sent = (booking.refunds || []).reduce((sum, refund) => sum + disbursed(refund), 0);
  const remaining = outstanding.reduce((sum, refund) => sum + Math.max(0, refund.amount - disbursed(refund)), 0);
  if (expectedCancellationId != null && detail?.cancellationId !== expectedCancellationId) {
    return <ViewportModal open labelledBy="recovery-title" onClose={onClose} panelClassName="max-w-xl">
      <div className="space-y-3 p-5"><h2 id="recovery-title" className="font-bold">Hồ sơ hủy · {booking.reservationCode}</h2>
        <p role="status">{error || (detail ? "Đơn đã có lần hủy khác. Hãy mở dòng nhật ký mới nhất." : "Đang tải hồ sơ hủy…")}</p>
        <button className={button} onClick={onClose}>Đóng</button></div>
    </ViewportModal>;
  }
  return <ViewportModal open labelledBy="recovery-title" onClose={onClose} busy={busy} panelClassName="max-w-xl">
    <header className="border-b p-5"><h2 id="recovery-title" className="text-xl font-bold text-[#0F2A43]">Hồ sơ hủy · {booking.reservationCode}</h2>
      <p className="mt-1 text-sm">{booking.customerName} · {names[booking.status] || booking.status}</p></header>
    <div className="min-h-0 flex-1 space-y-4 overflow-y-auto p-5 text-sm text-[#0F2A43]">
      <div className="rounded-xl bg-[#F1F0EA] p-4"><p>{booking.roomTypes?.map(r => r.roomTypeName + " × " + r.quantity).join(", ")}</p>
        <p>{date(booking.checkIn)} – {date(booking.checkOut)}</p>
        {detail?.totalPaid != null && <p>Đã thanh toán cho đơn {money(detail.totalPaid)}</p>}
        <p>Đã hoàn {money(sent)} · Còn phải hoàn {money(remaining)}</p>
        {booking.refunds?.filter(r => r.status !== "CANCELLED").map(refund => {
          const id = refund.refundId;
          const action = id && admin ? detail?.contactActions?.[id] : undefined;
          const note = id ? pauseReasons[id] || "" : "";
          return <div key={id} role="group" aria-label={"Khoản hoàn " + (refund.refundCode || "")} className="mt-2">
          <p className="text-xs">{refund.refundCode} · {refund.channel === "CASH_AT_COUNTER" ? "Tiền mặt" : "Chuyển khoản"} · {money(refund.amount)}</p>
          {refund.refundId && detail?.payoutStatuses?.[refund.refundId] && <p>{detail.payoutStatuses[refund.refundId]}</p>}
          {id && action && <div className="mt-2 space-y-2">
            {!action.paused && <label className="block font-semibold">Lý do tạm đóng
              <input className={field} maxLength={500} value={note} disabled={busy}
                onChange={e => setPauseReasons({ ...pauseReasons, [id]: e.target.value })}/>
            </label>}
            <button type="button" className={button} disabled={busy || (!action.paused && !note.trim())}
              onClick={() => void run("/refunds/" + id + "/recipient-contact",
                { version: action.version, paused: !action.paused, reason: action.paused ? undefined : note.trim() },
                action.paused ? "Đã mở lại khoản hoàn. Đang chờ khách gửi tài khoản." : "Đã tạm đóng và dừng nhắc khách. Số tiền còn phải hoàn vẫn được giữ lại.", id)}>
              {action.paused ? "Mở lại để hoàn tiền" : "Tạm đóng – chờ khách gửi tài khoản"}
            </button>
          </div>}
        </div>;
        })}
        {admin && booking.refunds?.filter(r => r.channel === "MANUAL_BANK_TRANSFER" && r.bankSummary && r.refundId).map(r =>
          <div key={r.refundId} className="mt-3">
            <RefundAccountEye key={"account-" + r.refundVersion} url={base + "/refunds/" + r.refundId + "/recipient-account"}
              label={"Tài khoản nhận tiền · " + r.refundCode} summary={r.bankSummary}/>
            {r.canRequestRecipientCorrection && r.refundId && r.refundVersion != null &&
              <ReportWrongAccount key={r.refundVersion} label="Yêu cầu khách sửa tài khoản" bookingId={booking.id} disabled={busy}
                refundId={r.refundId} version={r.refundVersion} needsEvidence={Boolean(r.payoutReconciliationRequired || r.needsPayoutReview)}
                onRequested={response => {
                  setResult(response.mailNeedsAttention ? "QR đã khóa. Hãy kiểm tra mục Email của đơn." : "Đã yêu cầu gửi email cho khách sửa tài khoản.");
                  void Promise.all([refresh(), onChanged()]).catch(cause => setError(getApiErrorMessage(cause, "Hãy mở lại hồ sơ để xem trạng thái mới.")));
                }}/>}
          </div>)}
        {admin && booking.refunds?.some(r => r.bankSummary) && <SavedRefundAccounts bookingId={booking.id}/>}
        {detail?.previousStatus && <p>Trước khi hủy · {names[detail.previousStatus] || detail.previousStatus}</p>}
        {detail?.reason && <p>Lý do hủy · {detail.reason} ({detail.actor})</p>}</div>
      {!detail && !error && <p role="status">Đang tải hồ sơ…</p>}
      {rr && <section><h3 className="font-bold">Yêu cầu khôi phục · {names[rr.status]}</h3><p>{rr.reason}</p>
        <p>{rr.requestedBy} · {date(rr.requestedAt)} · Đã liên hệ qua {rr.contactMethod}</p>{pending && <p>Hạn phê duyệt · {date(rr.expiresAt)}</p>}{rr.decisionReason && <p>{rr.decisionReason}</p>}</section>}
      {detail?.blocker && (booking.status === "CANCELLED" || detail.legacyPending) && <p className="rounded-lg bg-amber-50 p-3">{detail.blocker}</p>}
      {detail && !detail.cancellationId && !detail.legacyPending && <p>Đơn chưa có sự kiện hủy đủ dữ liệu để khôi phục trực tiếp.</p>}
      {(detail?.legacyPending || canRequest || pending) && <section className="space-y-3">
        {canRequest && <><p>Tồn phòng được kiểm tra lại khi admin duyệt yêu cầu.</p><label className="block font-semibold">Cách liên hệ khách
          <input maxLength={100} className={field} value={contact} disabled={busy} onChange={e=>setContact(e.target.value)}/></label>
          <label className="flex items-center gap-2"><input type="checkbox" checked={consent} disabled={busy} onChange={e=>setConsent(e.target.checked)}/>Khách đã xác nhận muốn giữ phòng</label></>}
        <label className="block font-semibold">{pending && admin ? "Căn cứ xác minh chưa chi tiền khi duyệt, hoặc lý do từ chối" : "Lý do thao tác"}
          <textarea maxLength={500} rows={2} className={field} value={reason} disabled={busy} onChange={e=>setReason(e.target.value)}/></label>
        <div className="flex flex-wrap gap-2">
        {detail?.legacyPending && <button className={button} disabled={busy || !reason.trim() || !!detail.blocker} onClick={()=>void run("/finalize",{reason},"Đã chốt hủy và giải phóng phòng.")}>Chốt hủy đặt phòng</button>}
        {canRequest && <button className={button} disabled={busy || !reason.trim() || !contact.trim() || !consent}
          onClick={()=>void run("/restorations",{cancellationId:detail?.cancellationId,reason,contact,consent},"Đã gửi yêu cầu khôi phục.")}>Yêu cầu khôi phục</button>}
        {pending && admin && <><button className={button} disabled={busy || !reason.trim() || !!detail?.blocker} onClick={()=>void run("/restorations/"+rr.id+"/approve",{reason},"Đã khôi phục đặt phòng.")}>Phê duyệt khôi phục</button>
          <button className={button} disabled={busy || !reason.trim()} onClick={()=>void run("/restorations/"+rr.id+"/reject",{reason},"Đã từ chối yêu cầu.")}>Từ chối</button></>}
        {pending && <button className={button} disabled={busy || !reason.trim()} onClick={()=>void run("/restorations/"+rr.id+"/withdraw",{reason},"Đã rút yêu cầu.")}>Rút yêu cầu của tôi</button>}
        </div></section>}
      {outstanding.map(r => r.refundId && bankTickets?.has(r.refundId) &&
        <button type="button" key={r.refundId} className={button} disabled={busy} onClick={bankTickets.get(r.refundId)}>
          Mở phiếu hoàn QR · {r.refundCode}
        </button>)}
      {admin && outstanding.some(r => !bankTickets?.has(r.refundId || "") && (r.needsPayoutReview || r.verifiedUnpaid)) && <section className="space-y-2 rounded-xl border p-3">
        <label className="block font-bold">Kết quả kiểm tra giao dịch tại ngân hàng hoặc tại quầy
          <textarea maxLength={500} className={field} value={reconciliation} onChange={e=>setReconciliation(e.target.value)}/></label>
        {outstanding.filter(r => !bankTickets?.has(r.refundId || "") && (r.needsPayoutReview || r.verifiedUnpaid)).map(r =>
          <button key={r.refundId} disabled={busy || !reconciliation.trim()} className={button} onClick={()=>void run("/refunds/"+r.refundId+(r.verifiedUnpaid?"/resume":"/verify-unpaid"),{reason:reconciliation},"Đã lưu kết quả đối soát.")}>
            {r.verifiedUnpaid ? "Mở lại khoản hoàn" : "Xác nhận chưa trả tiền"} · {r.refundCode}</button>)}
      </section>}
      {!!detail?.notices.length && <section aria-labelledby="booking-emails-title">
        <h3 id="booking-emails-title" className="font-bold">Email của đơn</h3>
        {failedChecks > 0 && <p role="status">Chưa kiểm tra được giờ gửi lại. Hệ thống sẽ tự thử lại.</p>}
        {detail.notices.map(n => {
          const waitingUntil = !n.canResend && n.resendAvailableAt;
          const hintId = "resend-hint-" + n.id;
          return <article key={n.id} className="mt-2 rounded-lg border p-3">
            <p className="font-semibold">{names[n.type]} · {names[n.status] || n.status}</p>
            <p>{refundTime(n.sent || n.created, "vi-VN", true)} · {n.attempts} lần thử</p>
            {n.error && <p>{n.error}</p>}
            {waitingUntil && <p id={hintId} className="mt-1">Có thể gửi lại từ <time dateTime={waitingUntil}>{refundTime(waitingUntil, "vi-VN", true)}</time> (giờ Việt Nam).</p>}
            {n.awaitingDeliveryResult && <p id={hintId} className="mt-1">Đang chờ kết quả của lần gửi trước.</p>}
            {(n.canResend || waitingUntil || n.awaitingDeliveryResult) && <button type="button" className={button + " mt-2"}
              disabled={busy || !n.canResend || failedChecks > 0} aria-describedby={waitingUntil || n.awaitingDeliveryResult ? hintId : undefined}
              onClick={() => void run("/notices/" + n.id + "/resend", {}, "Đã xếp hàng gửi lại email.")}>Gửi lại email</button>}
          </article>;
        })}
      </section>}
      {error && <p role="alert" className="text-rose-800">{error}</p>}{result && <p role="status" className="text-emerald-800">{result}</p>}
    </div><footer className="flex justify-end border-t p-4"><button className={button} onClick={onClose} disabled={busy}>Đóng</button></footer>
  </ViewportModal>;
}
