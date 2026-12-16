"use client";

import { useCallback, useEffect, useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { useDashboardRole } from "@/hooks/use-dashboard-role";
import { checkoutIssue, checkoutReason, formatVND } from "@/lib/checkout-reconciliation";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";

interface ReconciliationSnapshot {
  requiredAmount: number;
  acceptedAmount: number;
  outstandingAmount: number;
  deltaAmount: number;
  reservedRefundAmount: number;
  uncoveredRefundAmount: number;
  blockingReasons: string[];
}

interface ReconciliationRequest {
  id: number;
  reservationId: number;
  reservationCode: string;
  status: "PENDING" | "APPROVED" | "REJECTED" | "RESOLVED_AUTOMATICALLY" | "CANCELLED";
  mismatchSnapshot: ReconciliationSnapshot;
  reasonCode: string;
  reasonNote: string;
  requestedByName: string;
  requestedByRole: string;
  createdAtUtc: string;
}

interface PageResult<T> {
  content: T[];
  totalElements: number;
  totalPages: number;
  number: number;
  first: boolean;
  last: boolean;
}

type ResolutionDecision = "" | "RECOVER_PAYMENT" | "REJECT";

const unwrap = <T,>(response: { data?: { data?: T } | T }): T => {
  const payload = response.data;
  return payload && typeof payload === "object" && "data" in payload
    ? (payload as { data: T }).data
    : payload as T;
};

export default function ReconciliationRequestsPage() {
  const { localize } = useLanguage();
  const { role, isAdmin } = useDashboardRole();
  const [requests, setRequests] = useState<PageResult<ReconciliationRequest> | null>(null);
  const [page, setPage] = useState(0);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [selected, setSelected] = useState<ReconciliationRequest | null>(null);
  const [resolution, setResolution] = useState({
    decision: "" as ResolutionDecision,
    paymentProviderEventId: "",
    paymentTransactionId: "",
    reasonCode: "PROVIDER_EVENT_RECOVERED",
    note: "",
  });
  const [resolutionError, setResolutionError] = useState("");

  const loadRequests = useCallback(async () => {
    if (!isAdmin) return;
    setLoading(true);
    setError("");
    try {
      // Backend rechecks the visible PENDING queue and automatically removes
      // requests whose canonical financial state is already MATCHED.
      const response = await apiClient.get(
        `/api/admin/checkout-reconciliation-requests?status=PENDING&page=${page}&size=20`,
      );
      setRequests(unwrap<PageResult<ReconciliationRequest>>(response));
    } catch (requestError: unknown) {
      setError(getApiErrorMessage(requestError, localize("Không thể tải khu vực ngoại lệ đối soát.", "Unable to load reconciliation exceptions.")));
    } finally {
      setLoading(false);
    }
  }, [isAdmin, localize, page]);

  useEffect(() => { void loadRequests(); }, [loadRequests]);

  const openResolution = (request: ReconciliationRequest) => {
    setSelected(request);
    setResolution({
      decision: "",
      paymentProviderEventId: "",
      paymentTransactionId: "",
      reasonCode: "PROVIDER_EVENT_RECOVERED",
      note: "",
    });
    setResolutionError("");
  };

  const submitResolution = async () => {
    if (!selected || !resolution.decision) {
      setResolutionError(localize("Hãy chọn một quyết định xử lý.", "Choose a resolution decision."));
      return;
    }
    if (!resolution.note.trim()) {
      setResolutionError(localize("Bắt buộc ghi rõ căn cứ xử lý.", "A resolution note is required."));
      return;
    }

    const recoverPayment = resolution.decision === "RECOVER_PAYMENT";
    if (recoverPayment && (!resolution.paymentProviderEventId.trim() || !resolution.paymentTransactionId.trim())) {
      setResolutionError(localize("Nhập mã sự kiện SePay và mã giao dịch thanh toán cần liên kết.", "Enter a real SePay event and target payment."));
      return;
    }

    const payload: Record<string, unknown> = {
      approve: recoverPayment,
      reasonCode: recoverPayment ? "PROVIDER_EVENT_RECOVERED" : resolution.reasonCode,
      note: resolution.note.trim(),
    };
    if (recoverPayment) {
      payload.correctionType = "LINK_EXISTING_PAYMENT";
      payload.paymentProviderEventId = resolution.paymentProviderEventId.trim();
      payload.paymentTransactionId = resolution.paymentTransactionId.trim();
    }

    const scope = `checkout-reconciliation:${selected.id}:resolve:${resolution.decision}`;
    setLoading(true);
    setResolutionError("");
    try {
      await apiClient.patch(
        `/api/admin/checkout-reconciliation-requests/${selected.id}/resolve`,
        payload,
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } },
      );
      clearIdempotencyKey(scope);
      setSelected(null);
      await loadRequests();
    } catch (requestError: unknown) {
      setResolutionError(getApiErrorMessage(requestError, localize("Không thể xử lý ngoại lệ.", "Unable to resolve the exception.")));
    } finally {
      setLoading(false);
    }
  };

  if (role && !isAdmin) {
    return <main className="p-6"><div className="rounded-xl border border-amber-200 bg-amber-50 p-6 text-amber-900"><h1 className="text-xl font-bold">{localize("Khu vực chỉ dành cho quản trị viên", "ADMIN-only area")}</h1></div></main>;
  }

  return (
    <main className="space-y-5 p-4 sm:p-6">
      <header className="rounded-xl bg-[#0F2A43] px-6 py-5 text-white">
        <p className="text-[10px] font-bold uppercase tracking-[0.2em] text-[#D7B66D]">{localize("Chỉ dành cho quản trị viên", "Controlled exceptions · ADMIN only")}</p>
        <h1 className="mt-2 font-serif text-3xl font-bold">{localize("Ngoại lệ đối soát trả phòng", "Checkout reconciliation exceptions")}</h1>
        <p className="mt-2 max-w-3xl text-sm leading-6 text-white/80">{localize("Dành cho trường hợp số liệu vẫn lệch do lỗi kỹ thuật sau khi nhân viên đã kiểm tra. Tại đây, bạn không thể sửa số tiền, xóa công nợ hoặc trả phòng khi chưa đủ điều kiện.", "Use only after normal operations fail due to a technical inconsistency. This area cannot edit amounts, waive debt, or force checkout.")}</p>
      </header>

      <div className="rounded-xl border border-sky-200 bg-sky-50 px-4 py-3 text-sm text-sky-900">
        {localize("Yêu cầu tự đóng khi số liệu đã khớp sau khi thu tiền, hoàn tiền hoặc điều chỉnh phí.", "Requests close automatically when payments, refunds or fee corrections reconcile the balance.")}
      </div>

      {error && <p role="alert" className="rounded-xl border border-rose-200 bg-rose-50 p-4 text-sm font-semibold text-rose-700">{error}</p>}
      <section className="overflow-hidden rounded-xl border border-[#0F2A43]/10 bg-white shadow-sm">
        <div className="flex items-center justify-between border-b border-[#0F2A43]/10 px-5 py-4">
          <div><h2 className="font-bold text-[#0F2A43]">{localize("Đang chờ kiểm tra ngoại lệ", "Pending exception review")}</h2><p className="text-xs text-[#66727C]">{requests?.totalElements || 0} {localize("yêu cầu", "requests")}</p></div>
          <button type="button" disabled={loading} onClick={() => void loadRequests()} className="min-h-10 rounded-lg border px-4 text-xs font-bold text-[#0F2A43] transition hover:border-[#B8944F] disabled:opacity-50">{localize("Tải lại", "Refresh")}</button>
        </div>
        {loading && !requests ? <div className="space-y-3 p-5">{[1, 2, 3].map((item) => <div key={item} className="h-28 animate-pulse rounded-xl bg-[#F1F0EA]" />)}</div> : (
          <div className="grid gap-4 p-4 xl:grid-cols-2">
            {(requests?.content || []).map((request) => (
              <article key={request.id} className="rounded-xl border border-amber-200 bg-amber-50/50 p-5">
                <div className="flex flex-wrap items-start justify-between gap-3"><div><p className="font-mono text-xs font-bold text-[#80632F]">{request.reservationCode || `#${request.reservationId}`}</p><h3 className="mt-1 text-lg font-bold text-[#0F2A43]">{checkoutIssue(request.reasonCode, localize)}</h3><p className="mt-1 text-xs text-[#66727C]">{request.requestedByName} · {request.requestedByRole === "STAFF" ? localize("Nhân viên", "Staff") : request.requestedByRole === "ADMIN" ? localize("Quản trị viên", "Administrator") : request.requestedByRole} · {new Date(request.createdAtUtc).toLocaleString("vi-VN")}</p></div><span className="rounded-full bg-amber-700 px-3 py-1 text-[10px] font-black text-white">{localize("Chờ kiểm tra", "Pending review")}</span></div>
                <p className="mt-3 text-sm leading-6 text-[#0F2A43]">{request.reasonNote}</p>
                <div className="mt-4 grid gap-3 rounded-lg bg-white p-3 text-sm sm:grid-cols-2"><div><p className="text-xs text-[#66727C]">{request.mismatchSnapshot.reservedRefundAmount > 0 || request.mismatchSnapshot.uncoveredRefundAmount > 0 ? localize("Tạm tính sau hoàn", "Projected after refund") : localize("Đã thu", "Collected")}</p><p className="font-bold tabular-nums">{formatVND(request.mismatchSnapshot.acceptedAmount)}</p></div><div className="sm:text-right"><p className="text-xs text-[#66727C]">{localize("Tổng hóa đơn", "Bill total")}</p><p className="font-bold tabular-nums">{formatVND(request.mismatchSnapshot.requiredAmount)}</p></div></div>
                <ul className="mt-3 list-disc space-y-1 pl-5 text-xs text-amber-900">{request.mismatchSnapshot.blockingReasons.map((reason) => <li key={reason}>{checkoutReason(reason, localize)}</li>)}</ul>
                <div className="mt-4 text-right"><button type="button" onClick={() => openResolution(request)} className="min-h-10 rounded-lg bg-[#0F2A43] px-4 text-xs font-bold text-white transition hover:bg-[#091E30]">{localize("Kiểm tra ngoại lệ", "Review exception")}</button></div>
              </article>
            ))}
          </div>
        )}
        {!loading && !requests?.content?.length && <div className="px-6 py-16 text-center"><p className="font-serif text-xl font-bold text-[#0F2A43]">{localize("Không có ngoại lệ đang chờ", "No pending exceptions")}</p><p className="mt-2 text-sm text-[#66727C]">{localize("Bạn có thể xử lý các chênh lệch thông thường ngay khi đối soát trả phòng.", "Routine mismatches are handled directly on the checkout screen.")}</p></div>}
        {requests && requests.totalPages > 1 && <div className="flex items-center justify-between border-t px-5 py-4 text-xs"><span>{localize("Trang", "Page")} {requests.number + 1}/{requests.totalPages}</span><div className="flex gap-2"><button type="button" disabled={requests.first || loading} onClick={() => setPage((value) => Math.max(0, value - 1))} className="min-h-9 rounded-lg border px-3 font-bold disabled:opacity-40">{localize("Trước", "Previous")}</button><button type="button" disabled={requests.last || loading} onClick={() => setPage((value) => value + 1)} className="min-h-9 rounded-lg border px-3 font-bold disabled:opacity-40">{localize("Sau", "Next")}</button></div></div>}
      </section>

      <ViewportModal open={Boolean(selected)} onClose={() => setSelected(null)} labelledBy="reconciliation-resolution-title" busy={loading} panelClassName="max-w-xl">
        {selected && <section className="flex min-h-0 flex-1 flex-col">
          <header className="border-b border-[#0F2A43]/10 bg-[#FBFAF6] px-6 py-5"><p className="text-xs font-bold uppercase text-[#80632F]">{selected.reservationCode}</p><h2 id="reconciliation-resolution-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Kiểm tra ngoại lệ đối soát", "Review reconciliation exception")}</h2></header>
          <div className="lux-scrollbar min-h-0 flex-1 space-y-4 overflow-y-auto px-6 py-5">
            <fieldset><legend className="text-sm font-bold text-[#0F2A43]">{localize("Quyết định", "Decision")}</legend><div className="mt-2 grid gap-2 sm:grid-cols-2"><label className={`cursor-pointer rounded-lg border p-3 text-sm font-bold transition ${resolution.decision === "RECOVER_PAYMENT" ? "border-emerald-500 bg-emerald-50" : "hover:border-[#B8944F]"}`}><input type="radio" name="resolution-decision" checked={resolution.decision === "RECOVER_PAYMENT"} onChange={() => setResolution((current) => ({ ...current, decision: "RECOVER_PAYMENT", reasonCode: "PROVIDER_EVENT_RECOVERED" }))} className="mr-2" />{localize("Liên kết sự kiện SePay đã ghi nhận", "Recover real event")}</label><label className={`cursor-pointer rounded-lg border p-3 text-sm font-bold transition ${resolution.decision === "REJECT" ? "border-rose-500 bg-rose-50" : "hover:border-[#B8944F]"}`}><input type="radio" name="resolution-decision" checked={resolution.decision === "REJECT"} onChange={() => setResolution((current) => ({ ...current, decision: "REJECT", reasonCode: "INSUFFICIENT_EVIDENCE" }))} className="mr-2" />{localize("Từ chối / trả lại", "Reject / return")}</label></div></fieldset>
            {resolution.decision === "RECOVER_PAYMENT" && <div className="grid gap-3"><p className="rounded-lg border border-sky-200 bg-sky-50 p-3 text-xs leading-5 text-sky-900">{localize("Chỉ liên kết sự kiện SePay với giao dịch đã có. Bạn không thể nhập hoặc sửa số tiền tại đây.", "Only link an existing SePay event and payment. Amounts cannot be entered or edited here.")}</p><label className="block text-sm font-bold text-[#0F2A43]">{localize("Mã sự kiện SePay", "SePay provider event ID")} *<input value={resolution.paymentProviderEventId} onChange={(event) => setResolution((current) => ({ ...current, paymentProviderEventId: event.target.value }))} className="mt-2 min-h-11 w-full rounded-lg border px-3 font-mono text-sm" /></label><label className="block text-sm font-bold text-[#0F2A43]">{localize("Mã giao dịch thanh toán", "Payment transaction ID")} *<input value={resolution.paymentTransactionId} onChange={(event) => setResolution((current) => ({ ...current, paymentTransactionId: event.target.value }))} className="mt-2 min-h-11 w-full rounded-lg border px-3 font-mono text-sm" /></label></div>}
            {resolution.decision === "REJECT" && <label className="block text-sm font-bold text-[#0F2A43]">{localize("Lý do", "Reason")} *<select value={resolution.reasonCode} onChange={(event) => setResolution((current) => ({ ...current, reasonCode: event.target.value }))} className="mt-2 min-h-11 w-full rounded-lg border bg-white px-3 text-sm"><option value="INSUFFICIENT_EVIDENCE">{localize("Không đủ căn cứ", "Insufficient evidence")}</option><option value="RETURN_TO_NORMAL_OPERATION">{localize("Yêu cầu xử lý lại theo nghiệp vụ chuẩn", "Return to normal operation")}</option><option value="DUPLICATE_REQUEST">{localize("Yêu cầu trùng", "Duplicate request")}</option></select></label>}
            <label className="block text-sm font-bold text-[#0F2A43]">{localize("Căn cứ xử lý", "Resolution note")} *<textarea rows={4} maxLength={1000} value={resolution.note} onChange={(event) => { setResolution((current) => ({ ...current, note: event.target.value })); setResolutionError(""); }} className="mt-2 w-full resize-none rounded-lg border px-3 py-2 text-sm" /></label>
            {resolutionError && <p role="alert" className="rounded-lg bg-rose-50 p-3 text-sm font-semibold text-rose-700">{resolutionError}</p>}
            <p className="rounded-lg border border-[#0F2A43]/10 bg-[#F1F0EA] p-3 text-xs leading-5 text-[#0F2A43]">{localize("Hệ thống đối soát lại sau khi liên kết. Khi số liệu đã khớp, bạn vẫn cần trả phòng tại đơn đặt phòng.", "After linking, the system checks the balance again. Once it matches, complete checkout separately on the reservation.")}</p>
          </div>
          <footer className="flex flex-col-reverse gap-3 border-t px-6 py-4 sm:flex-row sm:justify-end"><button type="button" disabled={loading} onClick={() => setSelected(null)} className="min-h-11 rounded-lg border px-5 text-sm font-bold">{localize("Đóng", "Close")}</button><button type="button" disabled={loading || !resolution.decision || !resolution.note.trim()} onClick={() => void submitResolution()} className={`min-h-11 rounded-lg px-5 text-sm font-bold text-white disabled:opacity-50 ${resolution.decision === "RECOVER_PAYMENT" ? "bg-emerald-700" : "bg-rose-700"}`}>{loading ? localize("Đang xử lý...", "Processing...") : resolution.decision === "RECOVER_PAYMENT" ? localize("Xác minh & liên kết", "Verify & link") : localize("Từ chối yêu cầu", "Reject request")}</button></footer>
        </section>}
      </ViewportModal>
    </main>
  );
}
