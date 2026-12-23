"use client";

import { browserSession } from '@/lib/browser-storage';
import Link from "next/link";
import { useCallback, useEffect, useState } from "react";
import { apiClient, publicApiClient, authSession, getApiErrorMessage } from "@/lib/api";
import RefundRecipientForm from "@/components/refunds/RefundRecipientForm";

type Notice = {
  reservationId: number; reservationCode: string; status: string; refundStatus?: string;
  amount?: number; canEdit: boolean; correctionRequested?: boolean; payoutStartedAt?: string; payoutReconciliationRequired?: boolean; checkIn: string; checkOut: string;
  recipient?: { bankName?: string; accountNumberMasked?: string };
};
const labels: Record<string, string> = {
  STAFF_REJECTED: "Đã từ chối", DRAFT: "Chờ xác nhận", CONFIRMED: "Đã xác nhận", CANCELLED: "Đã hủy", CANCELLATION_PENDING: "Chờ duyệt hủy",
  CHECKED_IN: "Đã nhận phòng", CHECKED_OUT: "Đã trả phòng", NO_SHOW: "Khách không đến",
  AWAITING_CUSTOMER_INFO: "Chờ thông tin nhận tiền", REQUESTED: "Chờ hoàn tiền", PROCESSING: "Đang đối soát",
  READY_FOR_MANUAL_TRANSFER: "Chờ chuyển tiền", SUCCEEDED: "Đã hoàn tiền", FAILED: "Hoàn tiền thất bại", MANUAL_REVIEW: "Chờ đối soát",
};

export default function BookingNoticePage() {
  const [link, setLink] = useState<{ id: string; token?: string }>();
  const [notice, setNotice] = useState<Notice>();
  const [error, setError] = useState("");
  const [login, setLogin] = useState(false);
  useEffect(() => {
    const url = new URL(window.location.href);
    const id = url.searchParams.get("id") || "";
    if (!/^[1-9]\d{0,17}$/.test(id)) { setError("Liên kết đặt phòng không hợp lệ."); return; }
    const key = "booking-notice-token:" + id;
    const fragment = new URLSearchParams(url.hash.slice(1)).get("token");
    if (fragment) { browserSession.setItem(key, fragment); window.history.replaceState(null, "", url.pathname + url.search); }
    setLink({ id, token: fragment || browserSession.getItem(key) || undefined });
  }, []);
  const refresh = useCallback(async () => {
    if (!link) return;
    try {
      const user = link.token ? null : await authSession.getCurrentUser(false);
      if (!link.token && !user) { setLogin(true); return; }
      const response = await (user ? apiClient : publicApiClient).get<Notice>("/api/booking-notices/" + link.id,
        link.token ? { headers: { "X-Notice-Token": link.token } } : undefined);
      setNotice(response.data); setError("");
    } catch (cause) { setError(getApiErrorMessage(cause, "Không thể mở liên kết. Vui lòng liên hệ khách sạn để được cấp lại.")); }
  }, [link]);
  useEffect(() => { void refresh(); }, [refresh]);
  return <main className="mx-auto min-h-[55vh] max-w-2xl px-4 py-12">
    <h1 className="mb-5 text-2xl font-bold text-[#0F2A43]">Thông tin đặt phòng</h1>
    {error && <p role="alert" className="rounded-xl bg-rose-50 p-4 text-rose-900">{error}</p>}
    {login && link && <Link className="inline-block rounded-lg bg-[#0F2A43] px-5 py-3 text-white" href="/login"
      onClick={() => browserSession.setItem("booking-notice-after-login", link.id)}>Đăng nhập để mở đơn</Link>}
    {!notice && !login && !error && <p role="status">Đang tải thông tin đặt phòng…</p>}
    {notice && <section className="space-y-4 rounded-2xl border bg-white p-5 text-[#0F2A43]">
      <h2 className="text-lg font-bold">{notice.reservationCode} · {labels[notice.status] || notice.status}</h2>
      <p>{new Date(notice.checkIn).toLocaleString("vi-VN")} – {new Date(notice.checkOut).toLocaleString("vi-VN")}</p>
      {notice.refundStatus && <p>Khoản hoàn {notice.amount?.toLocaleString("vi-VN")} đ · {notice.refundStatus === "AWAITING_CUSTOMER_INFO" && notice.payoutReconciliationRequired
        ? "Khách sạn đang kiểm tra giao dịch ngân hàng" : notice.refundStatus === "CANCELLED" ? "Đã hủy yêu cầu hoàn" : labels[notice.refundStatus]}</p>}
      {!notice.canEdit && notice.recipient && notice.refundStatus !== "CANCELLED" && <div className="rounded-xl bg-slate-50 p-4">
        <p>Tài khoản nhận hoàn · {notice.recipient.bankName} · {notice.recipient.accountNumberMasked}</p>
        <p className="mt-1 text-sm">{notice.payoutStartedAt && notice.refundStatus !== "SUCCEEDED"
          ? "Nhân viên đã bắt đầu chuyển lúc " + new Date(notice.payoutStartedAt).toLocaleString("vi-VN", {timeZone:"Asia/Ho_Chi_Minh"}) + ". Nếu thông tin sai, hãy liên hệ khách sạn."
          : "Tài khoản đã khóa để kiểm tra khoản hoàn."}</p>
      </div>}
      {notice.canEdit && notice.correctionRequested && <p role="status">Khách sạn đang chờ bạn sửa tài khoản. Hãy kiểm tra ngân hàng, số tài khoản và tên chủ tài khoản rồi bấm Lưu thông tin nhận tiền.</p>}
      {notice.canEdit && link && <RefundRecipientForm reservationId={notice.reservationId} noticeId={link.id} noticeToken={link.token} correctionRequested={notice.correctionRequested}
        route="MANUAL_BANK_TRANSFER" status={notice.recipient ? "SUBMITTED" : "REQUIRED"}
        bankSummary={[notice.recipient?.bankName, notice.recipient?.accountNumberMasked].filter(Boolean).join(" · ")}
        onSaved={() => void refresh()} />}
    </section>}
  </main>;
}
