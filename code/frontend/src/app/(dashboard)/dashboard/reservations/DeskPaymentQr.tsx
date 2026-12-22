/* eslint-disable @next/next/no-img-element */
"use client";

import { useEffect, useRef, useState } from "react";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import ViewportModal from "@/components/UI/ViewportModal";
import { apiClient, getApiErrorCode, getApiErrorStatus, OperatorChangedError } from "@/lib/api";
import type { ReservationItem } from "./page";

export type DeskQr = { transactionId: string; bookingId?: number };
type Result = DeskQr & {
  provider: string;
  purpose: string;
  status: string;
  message?: string;
  reservationCode?: string;
  transactionReference?: string;
  expectedAmount?: number;
  amount?: number;
  acceptedAmount?: number;
  receivedAmount?: number;
  orderMatched?: boolean;
  refundOutstandingAmount?: number;
  refundedAmount?: number;
  qrCodeUrl?: string;
  bankAccountNumber?: string;
  bankName?: string;
  accountHolder?: string;
  transferContent?: string;
  expiresAt?: string;
};
type Issue = "unavailable" | "denied" | "missing" | "unlinked";
type Props = {
  source: DeskQr;
  onExit: (reservation?: ReservationItem, view?: boolean) => void;
};

function isPending(payment: Result) {
  return payment.status === "PENDING" || payment.status === "PROCESSING";
}

function needsReview(payment: Result) {
  if (payment.status === "REFUNDED") return false;
  return payment.orderMatched === false || (payment.refundOutstandingAmount ?? 0) > 0
    || payment.status === "REFUND_PENDING" || payment.status === "REVIEW_REQUIRED";
}

function isReceipt(payment: Result) {
  return payment.status === "SUCCESS" && payment.acceptedAmount !== 0
    && !payment.refundedAmount && !needsReview(payment);
}

async function copyValue(value: string) {
  if (navigator.clipboard?.writeText) return navigator.clipboard.writeText(value);
  const previous = document.activeElement;
  const text = document.createElement("textarea");
  text.value = value;
  text.readOnly = true;
  text.style.cssText = "position:fixed;opacity:0";
  document.body.appendChild(text);
  try {
    text.select();
    if (!document.execCommand("copy")) throw new Error("Copy failed");
  } finally {
    text.remove();
    if (previous instanceof HTMLElement) previous.focus({ preventScroll: true });
  }
}

function remaining(seconds: number) {
  return [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
    .slice(seconds >= 3600 ? 0 : 1).map(n => String(n).padStart(2, "0")).join(":");
}

export default function DeskPaymentQr({ source, onExit }: Props) {
  const { localize: t, localeTag } = useLanguage();
  const [payment, setPayment] = useState<Result>();
  const [reservation, setReservation] = useState<ReservationItem>();
  const [issue, setIssue] = useState<Issue>();
  const [reading, setReading] = useState(true);
  const [now, setNow] = useState(Date.now);
  const [copy, setCopy] = useState("");
  const [imageError, setImageError] = useState(false);
  const exit = useRef(onExit);
  const check = useRef<() => void>(() => {});
  const view = useRef<() => void>(() => {});
  const { transactionId, bookingId } = source;
  useEffect(() => { exit.current = onExit; }, [onExit]);

  // One request at a time per open dialog. A manual read never performs the automatic return.
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let poll: number | undefined;
    let active = true;
    const current = () => active && new URLSearchParams(window.location.hash.slice(1)).get("desk-qr") === transactionId;
    let attempts = 0;
    let busy = false;
    let pending = true;
    let expectedBookingId = bookingId;
    let linked: ReservationItem | undefined;
    let last: Result | undefined;

    const readBooking = async (result: Result) => {
      if (!result.bookingId || !Number.isSafeInteger(result.bookingId) || result.bookingId < 1
        || (expectedBookingId != null && result.bookingId !== expectedBookingId)) return;
      const { data } = await apiClient.get(`/api/reservations/${result.bookingId}`, { signal });
      const item: ReservationItem = data?.data ?? data;
      if (item?.id !== result.bookingId || !item.reservationCode
        || (result.reservationCode && result.reservationCode !== item.reservationCode)
        || (item.roomTypes?.reduce((n, row) => n + row.quantity, 0) ?? 0) > 1) return;
      expectedBookingId = item.id;
      return item;
    };

    async function read(mode: "auto" | "manual" | "view") {
      if (!current() || busy || (mode === "auto" && (!pending || document.hidden))) return;
      window.clearTimeout(poll);
      busy = true;
      setReading(true);
      try {
        if (mode === "view" && last) {
          const item = await readBooking(last);
          if (!current()) return;
          if (item) {
            exit.current(item, true);
            return;
          }
          linked = undefined;
          setReservation(undefined);
          setPayment(undefined);
          setIssue("missing");
          pending = false;
          return;
        }
        attempts++;
        const { data } = await apiClient.get(`/api/payments/result/${encodeURIComponent(transactionId)}`, { signal });
        if (!current()) return;
        const result: Result = data?.data ?? data;
        if (result?.transactionId !== transactionId || result.provider !== "SEPAY"
          || result.purpose !== "FINAL_PAYMENT" || !result.status) {
          linked = undefined;
          setReservation(undefined);
          setPayment(undefined);
          setIssue("missing");
          pending = false;
          return;
        }
        if (!linked || result.bookingId !== linked.id || result.reservationCode !== last?.reservationCode) {
          linked = await readBooking(result);
          if (!current()) return;
          setReservation(linked);
        }
        if (!linked) {
          setPayment(undefined);
          setIssue(result.bookingId == null ? "unlinked" : "missing");
          pending = false;
          return;
        }
        const expiry = Date.parse(result.expiresAt || "");
        const expired = Number.isFinite(expiry) && expiry <= Date.now();
        pending = isPending(result) && !expired && !needsReview(result);
        last = result;
        setNow(Date.now());
        setImageError(false);
        setPayment(result);
        setIssue(undefined);
        if (mode === "auto" && isReceipt(result)) {
          exit.current(linked);
        }
      } catch (error) {
        if (!current()) return;
        const status = getApiErrorStatus(error);
        const denied = status === 401 || status === 403 || getApiErrorCode(error) === 5086
          || error instanceof OperatorChangedError;
        if (denied || status === 404) {
          linked = undefined;
          setReservation(undefined);
          pending = false;
        }
        setPayment(undefined);
        setIssue(denied ? "denied" : status === 404 ? "missing" : "unavailable");
      } finally {
        busy = false;
        if (current()) {
          setReading(false);
          // Same retry bounds as the payment result screen, including a missing expiry.
          const deadline = Date.parse(last?.expiresAt || "");
          if (Number.isFinite(deadline) ? Date.now() >= deadline : attempts >= (last ? 100 : 20)) pending = false;
          if (pending && !document.hidden) poll = window.setTimeout(resume, 3000);
        }
      }
    }
    function resume() { void read("auto"); }
    check.current = () => void read("manual");
    view.current = () => void read("view");
    window.addEventListener("focus", resume);
    window.addEventListener("online", resume);
    document.addEventListener("visibilitychange", resume);
    resume();
    return () => {
      active = false;
      controller.abort();
      window.clearTimeout(poll);
      window.removeEventListener("focus", resume);
      window.removeEventListener("online", resume);
      document.removeEventListener("visibilitychange", resume);
    };
  }, [bookingId, transactionId]);

  useEffect(() => {
    if (!copy) return;
    const timer = window.setTimeout(() => setCopy(""), 2000);
    return () => window.clearTimeout(timer);
  }, [copy]);

  const expiry = Date.parse(payment?.expiresAt || "");
  const countdown = payment && isPending(payment) && Number.isFinite(expiry) && now < expiry;
  useEffect(() => {
    if (!countdown) return;
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [countdown]);
  // PaymentSessionExpiryService uses CANCELLED for both timeout and intentional abandonment.
  const expired = payment && (payment.status === "EXPIRED" || (isPending(payment) && now >= expiry)
    || (payment.status === "CANCELLED" && payment.message === "Phiên thanh toán đã hết hạn"));
  const review = payment && needsReview(payment);
  const paid = payment && isReceipt(payment);
  const showQr = payment && reservation?.status === "CHECKED_IN" && payment.status === "PENDING" && !review && !expired
    && countdown && !payment.receivedAmount && !payment.acceptedAmount && payment.qrCodeUrl;
  const money = (n?: number) => n == null ? "—" : n.toLocaleString(localeTag, { style: "currency", currency: "VND" });
  const amount = payment?.expectedAmount ?? payment?.amount;
  const status = issue === "denied" ? t("Không còn quyền xem. Vui lòng kiểm tra phiên đăng nhập.", "Access denied. Check your session.")
    : issue === "missing" ? t("Liên kết giao dịch không còn hợp lệ.", "This payment link is no longer valid.")
    : issue === "unlinked" ? t("Giao dịch chưa gắn với đơn đặt phòng.", "No reservation linked to this transaction.")
    : issue ? t("Chưa tải được trạng thái. Hãy kiểm tra lại giao dịch, đừng chuyển lại.", "Status unavailable. Check again before any further payment.")
    : !payment ? t("Đang tải giao dịch…", "Loading transaction…")
    : review ? t("Chờ đối soát. Không chuyển thêm tiền.", "Awaiting reconciliation. Do not send another payment.")
    : paid ? t("Đã nhận tiền", "Payment received")
    : expired ? t("QR đã hết hạn. Không dùng lại mã này.", "QR expired. Do not reuse this code.")
    : payment.status === "FAILED" ? t("Giao dịch không thành công. Kiểm tra trước khi thu lại.", "Payment failed. Check before collecting again.")
    : payment.status === "CANCELLED" ? t("Giao dịch đã hủy.", "Transaction cancelled.")
    : payment.status === "REFUNDED" ? t("Giao dịch đã hoàn tiền.", "Payment refunded.")
    : (payment.refundedAmount ?? 0) > 0 ? t("Đã ghi nhận hoàn tiền.", "Refund recorded.")
    : showQr ? t("Đang chờ ngân hàng xác nhận", "Awaiting bank confirmation")
    : t("Chưa xác định kết quả. Không chuyển lại tiền.", "Payment unconfirmed. Do not send money again.");
  const field = (key: string, label: string, display: string, value: string, note?: string) => (
    <div className="flex items-center justify-between gap-3 rounded-lg border border-[#0F2A43]/10 bg-white p-4">
      <div className="min-w-0">
        <p className="text-xs font-semibold text-[#66727C]">{label}</p>
        <p className={key === "amount" ? "mt-1 text-2xl font-extrabold" : "mt-1 break-all font-mono font-bold"}>{display}</p>
        {note && <p className="mt-1 text-xs">{note}</p>}
      </div>
      <button type="button" className="min-h-11 shrink-0 rounded-lg border border-[#0F2A43]/20 px-3 text-xs font-bold"
        aria-label={t("Sao chép", "Copy") + " " + label} onClick={async () => {
          try { await copyValue(value); setCopy(key); }
          catch { setCopy("error"); }
        }}>{copy === key ? t("Đã sao chép", "Copied") : t("Sao chép", "Copy")}</button>
    </div>
  );
  const action = "min-h-11 flex-1 rounded-lg px-3 py-2 text-sm font-bold focus-visible:outline-offset-2 disabled:opacity-60";
  const back = () => onExit(reservation);
  return (
    <ViewportModal open onClose={back} labelledBy="desk-qr-title" testId="desk-payment-qr" panelClassName="max-w-5xl" zIndexClassName="z-[95]">
      <div className="lux-scrollbar min-h-0 overflow-y-auto p-4 text-[#0F2A43] [overflow-wrap:anywhere] sm:p-6">
        <header className="mb-4 flex items-start justify-between gap-3">
          <div>
            <h2 id="desk-qr-title" tabIndex={-1} data-modal-autofocus className="text-xl font-bold">{t("Thanh toán QR", "QR payment")}</h2>
            <p role="status" className="mt-1 font-semibold">{status}</p>
          </div>
          <button type="button" className="min-h-11 min-w-11 rounded-full border text-xl" onClick={back} aria-label={t("Đóng mã QR", "Close QR")}>×</button>
        </header>
        {payment && showQr && (
          <section className="grid overflow-hidden rounded-2xl border border-[#0F2A43]/10 bg-[#FBFAF6] lg:grid-cols-[360px_1fr]">
            <div className="flex flex-col items-center justify-center gap-4 bg-[#EAE2D2] p-5">
              <div className="flex w-full items-center justify-between gap-2">
                <div><b>VietQR</b><p className="text-xs">{t("Quét bằng ứng dụng ngân hàng", "Scan with your banking app")}</p></div>
                {countdown && <span role="timer" className="shrink-0 rounded-lg border border-[#B8944F]/45 bg-white px-3 py-2 text-right">
                  <span className="block text-[10px] font-bold uppercase text-[#66727C]">{t("Còn lại", "Remaining")}</span>
                  <b className="font-mono text-lg">{remaining(Math.ceil((expiry - now) / 1000))}</b>
                </span>}
              </div>
              {imageError ? <p role="alert">{t("Chưa tải được mã QR.", "Could not load the QR code.")}</p> :
                <img alt={t("Mã QR thanh toán", "Payment QR code")} src={payment.qrCodeUrl} onError={() => setImageError(true)}
                  className="aspect-square w-full max-w-[19rem] rounded-xl bg-white object-contain p-3" />}
              <p className="text-center text-xs text-[#66727C]">{t("Không cần bấm xác nhận sau khi chuyển khoản", "No confirmation button is needed after transfer")}</p>
            </div>
            <div className="min-w-0 space-y-3 p-4 sm:p-6">
              <p className="text-xs font-bold uppercase tracking-widest text-[#80632F]">{t("Thanh toán an toàn", "Secure payment")}</p>
              <h3 className="text-xl font-extrabold">{t("Chi tiết chuyển khoản", "Transfer details")}</h3>
              {amount != null && field("amount", t("Số tiền cần chuyển", "Transfer amount"), money(amount), String(amount))}
              {payment.bankAccountNumber && field("account", t("Tài khoản nhận", "Recipient account"), payment.bankAccountNumber,
                payment.bankAccountNumber, [payment.bankName, payment.accountHolder].filter(Boolean).join(" · "))}
              {payment.transferContent && field("content", t("Nội dung chuyển khoản", "Transfer content"), payment.transferContent, payment.transferContent)}
              <span className="sr-only" role="status">{copy && copy !== "error" ? t("Đã sao chép", "Copied") : ""}</span>
              {copy === "error" && <p role="alert">{t("Hãy chọn và sao chép thủ công.", "Select and copy the text manually.")}</p>}
              <ol aria-label={t("Các bước thanh toán", "Payment steps")} className="grid gap-2 sm:grid-cols-3">
                {[t("Quét QR", "Scan QR"), t("Chuyển đúng tiền", "Pay exact amount"), t("Chờ ghi nhận tiền", "Wait for receipt")].map((step, i) => (
                  <li key={step} className="flex items-center gap-2 rounded-lg border border-[#0F2A43]/10 bg-white p-2 text-xs font-bold">
                    <span className="grid h-6 w-6 shrink-0 place-items-center rounded-full bg-[#0F2A43] text-white">{i + 1}</span>{step}
                  </li>
                ))}
              </ol>
              <p className="rounded-lg bg-emerald-50 p-3 text-xs font-semibold leading-5 text-emerald-900">{t("Tự kiểm tra mỗi 3 giây. Nếu khách đã chuyển, hãy chờ ngân hàng xác nhận.", "Checks every 3 seconds. If the guest has paid, wait for the bank to confirm.")}</p>
            </div>
          </section>
        )}
        {payment && <dl className="mt-4 divide-y divide-[#0F2A43]/10 rounded-xl bg-[#F1F0EA] px-4 text-sm">
          {[
            [t("Mã đặt phòng", "Reservation code"), reservation?.reservationCode],
            [t("Mã thanh toán", "Payment code"), payment.transferContent || payment.transactionReference],
            [t("Số tiền yêu cầu", "Requested amount"), money(amount)],
            [t("Số tiền đã nhận", "Amount received"), payment.receivedAmount != null ? money(payment.receivedAmount) : undefined],
            [t("Đã hoàn thực tế", "Completed refund"), payment.refundedAmount ? money(payment.refundedAmount) : undefined],
            [t("Còn chờ hoàn", "Refund outstanding"), payment.refundOutstandingAmount ? money(payment.refundOutstandingAmount) : undefined],
            [t("Trạng thái", "Status"), status],
            [t("Hết hạn lúc", "Expires at"), Number.isFinite(expiry) ? new Date(expiry).toLocaleString(localeTag,
              { day: "2-digit", month: "2-digit", year: "numeric", hour: "2-digit", minute: "2-digit", timeZone: "Asia/Ho_Chi_Minh" }) + " (GMT+7)" : undefined],
            [t("Cổng thanh toán", "Payment gateway"), t("Thanh toán QR", "QR payment")],
          ].map(([key, value]) => value && <div key={key} className="flex flex-wrap justify-between gap-2 py-2">
            <dt>{key}</dt><dd className="min-w-0 text-right font-semibold">{value}</dd>
          </div>)}
        </dl>}
        <div className="mt-5 flex flex-col gap-3 sm:flex-row" data-testid="desk-qr-actions">
          {reservation && <button type="button" className={action + " border border-[#0F2A43]"} onClick={() => view.current()} disabled={reading}>{t("Xem đơn", "View reservation")}</button>}
          <button type="button" className={action + " border border-amber-700 text-amber-900"} onClick={() => check.current()}
            disabled={reading || issue === "denied" || issue === "missing"} aria-describedby="desk-qr-help">
            {reading ? t("Đang kiểm tra…", "Checking…") : t("Kiểm tra giao dịch", "Check transaction")}
          </button>
          <button type="button" className={action + " bg-[#0F2A43] text-white"} onClick={back}>{t("Quay lại Thanh toán", "Back to payments")}</button>
        </div>
        <p id="desk-qr-help" className="mt-3 text-center text-xs text-[#66727C]">{t("Nút kiểm tra chỉ cập nhật trạng thái giao dịch.", "Checking only updates the transaction status.")}</p>
      </div>
    </ViewportModal>
  );
}
