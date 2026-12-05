"use client";

import { useRef, useState } from "react";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";

export type CorrectionEmail = {
  noticeId: number;
  status: string;
  deliveryStatus?: string | null;
  sentAt?: string | null;
  nextAttemptAt?: string | null;
  resendAvailableAt?: string | null;
  canResendNow: boolean;
  acceptanceUncertain: boolean;
};

const deliveryLabels: Record<string, [string, string]> = {
  DELIVERED: ["Đã giao đến hộp thư của khách.", "Delivered to the guest’s mailbox."],
  DEFERRED: ["Hộp thư của khách đang nhận chậm.", "Delivery to the guest’s mailbox is delayed."],
  SOFT_BOUNCE: ["Hộp thư của khách tạm thời chưa nhận được email.", "The guest’s mailbox is temporarily unavailable."],
  HARD_BOUNCE: ["Hộp thư của khách từ chối nhận email. Hãy kiểm tra địa chỉ.", "The mailbox rejected the email. Check the address."],
  INVALID_EMAIL: ["Địa chỉ email của khách không hợp lệ.", "The guest’s email address is invalid."],
  BLOCKED: ["Email đã bị chặn.", "Delivery was blocked."],
  SPAM: ["Email bị báo là thư rác.", "The email was reported as spam."],
  ERROR: ["Gửi email thất bại.", "Email delivery failed."],
};
const sendLabels: Record<string, [string, string]> = {
  PENDING: ["Đang chờ gửi.", "Queued to send."],
  PROCESSING: ["Đang gửi.", "Sending."],
  SENT: ["Đã gửi. Chưa có xác nhận từ hộp thư của khách.", "Sent. Mailbox delivery is not yet confirmed."],
  FAILED: ["Gửi lỗi. Hệ thống sẽ thử lại.", "Sending failed. The system will retry."],
  PERMANENT_FAILURE: ["Gửi thất bại.", "Sending failed."],
  REVIEW_REQUIRED: ["Chưa rõ email đã gửi thành công hay chưa.", "The result of the previous send is unknown."],
  SUPERSEDED: ["Đã dừng gửi yêu cầu này.", "This request was withdrawn."],
};

export function correctionEmailLabel(email: CorrectionEmail): [string, string] {
  if (email.acceptanceUncertain && email.status !== "PROCESSING")
    return sendLabels.REVIEW_REQUIRED;
  return deliveryLabels[email.deliveryStatus || ""] || sendLabels[email.status]
    || ["Chưa rõ trạng thái gửi.", "The email status is unknown."];
}

export function refundTime(value: string, locale: string, seconds = false) {
  return new Intl.DateTimeFormat(locale, { timeZone: "Asia/Ho_Chi_Minh", hourCycle: "h23",
    hour: "2-digit", minute: "2-digit", second: seconds ? "2-digit" : undefined,
    day: "2-digit", month: "2-digit", year: "numeric" }).format(new Date(value));
}

export default function CorrectionEmailStatus({ bookingId, email }: { bookingId: number; email?: CorrectionEmail | null }) {
  const { localize, localeTag } = useLanguage();
  const [busy, setBusy] = useState(false);
  const [resent, setResent] = useState(false);
  const [error, setError] = useState("");
  const sending = useRef(false);

  async function resend() {
    if (!email?.canResendNow || sending.current || resent) return;
    sending.current = true;
    setBusy(true);
    setError("");
    const scope = `booking:${bookingId}:resend-notice:${email.noticeId}`;
    try {
      await apiClient.post(`/api/reservation-operations/${bookingId}/notices/${email.noticeId}/resend`, {},
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
      setResent(true);
      clearIdempotencyKey(scope);
    } catch (cause) {
      setError(getApiErrorMessage(cause, localize("Chưa gửi lại được email. Hãy thử lại.", "Could not resend the email. Try again.")));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  return <section className="my-2 space-y-2 rounded-lg border border-amber-200 bg-amber-50 p-3 text-sm">
    <h4 className="font-bold">{localize("Đang chờ khách sửa tài khoản. Mã QR tạm khóa.", "Waiting for the customer to correct the account. The QR code is locked.")}</h4>
    <p role="status"><span className="font-semibold">{localize("Email yêu cầu sửa tài khoản", "Account correction email")}</span>
      {" · "}{email ? localize(...correctionEmailLabel(email)) : localize("Chưa có thông tin gửi email.", "No email status is available yet.")}</p>
    {email?.sentAt && <p>{localize("Gửi lúc", "Sent at")} {refundTime(email.sentAt, localeTag)} ({localize("giờ Việt Nam", "Vietnam time")}).</p>}
    {email?.nextAttemptAt && <p>{localize("Hệ thống sẽ thử lại từ", "The system will retry from")} {refundTime(email.nextAttemptAt, localeTag, true)} ({localize("giờ Việt Nam", "Vietnam time")}).</p>}
    {email && (resent ? <p role="status">{localize("Đã yêu cầu gửi lại email.", "Resend requested.")}</p> : <>
      <p>{email.canResendNow ? localize("Có thể gửi lại ngay.", "You can resend now.")
        : email.resendAvailableAt ? `${localize("Có thể gửi lại từ", "You can resend from")} ${refundTime(email.resendAvailableAt, localeTag, true)} (${localize("giờ Việt Nam", "Vietnam time")}).`
        : email.status === "SUPERSEDED" ? localize("Yêu cầu này đã kết thúc.", "This request has ended.")
        : localize("Hãy chờ kết quả lần gửi trước khi gửi lại.", "Wait for the previous send to be resolved before resending.")}</p>
      <button type="button" disabled={!email.canResendNow || busy} onClick={() => void resend()}
        className="min-h-11 rounded-lg border border-[#0F2A43]/30 px-3 font-bold disabled:opacity-50">
        {busy ? localize("Đang gửi yêu cầu…", "Requesting…") : localize("Gửi lại email", "Resend email")}</button>
    </>)}
    {error && <p role="alert" className="text-rose-800">{error}</p>}
  </section>;
}
