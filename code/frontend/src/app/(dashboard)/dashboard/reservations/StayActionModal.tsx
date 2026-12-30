"use client";

import { useEffect, useRef, useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorCode, getApiErrorMessage } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import { formatVND } from "@/lib/checkout-reconciliation";

interface Stay {
  id: number;
  reservationCode: string;
  checkOut: string;
  paidAmount?: number;
}

interface Preview {
  reservationId: number;
  rooms: string[];
  newCheckOut: string;
  oldCheckOut: string;
  oldTotal: number;
  pricingDelta: number;
  serviceDelta: number;
  newTotal: number;
  paid: number;
  remaining: number;
}

interface Props {
  stay: Stay;
  mode: "extend" | "reject";
  onClose: () => void;
  onComplete: (message: string) => void;
}

// API values are wall times at the hotel. Do not convert them to the device's time zone.
const localTime = (value: string) => value.slice(0, 16).replace("T", " ");

export default function StayActionModal({ stay, mode, onClose, onComplete }: Props) {
  const { localize: t } = useLanguage();
  const [date, setDate] = useState(stay.checkOut.slice(0, 16));
  const [checkout, setCheckout] = useState(stay.checkOut);
  const [blocked, setBlocked] = useState(false);
  const [refresh, setRefresh] = useState(false);
  const revision = useRef(0);
  useEffect(() => () => { revision.current++; }, []);
  const [quote, setQuote] = useState<Preview>();
  const [reason, setReason] = useState("");
  const [channel, setChannel] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [unknown, setUnknown] = useState(false);
  const extend = mode === "extend";
  const needsChannel = (stay.paidAmount ?? 0) > 0;
  const url = extend ? `/api/reservations/${stay.id}/extend` : `/api/reservations/confirm/${stay.id}/reject`;
  const scope = extend ? `extend:${stay.id}:${date}` : `reject-confirmation:${stay.id}`;
  const done = () => {
    clearIdempotencyKey(scope);
    onComplete(extend ? t("Đã gia hạn lưu trú.", "Stay extended.") : t("Đã từ chối xác nhận đơn.", "Booking declined."));
  };
  const denied = t("Phiên hoặc quyền đã thay đổi. Hãy kiểm tra tài khoản.", "Session or access changed. Check your account.");
  const submit = async () => {
    if (busy || blocked) return;
    const request = ++revision.current;
    const active = () => request === revision.current;
    setError("");
    setBusy(true);
    const preview = extend && !quote;
    const readCurrent = async (invalidDate = false) => {
      setQuote(undefined);
      setRefresh(true);
      try {
        const { data } = await apiClient.get(`/api/reservations/${stay.id}`);
        if (!active()) return;
        const current = data.data ?? data;
        if (current.id !== stay.id || !current.checkOut) throw new Error("Invalid stay");
        const changed = localTime(current.checkOut) !== localTime(checkout);
        setCheckout(current.checkOut);
        setRefresh(false);
        if (unknown) {
          setError(t("Đã đọc lại đơn. Kiểm tra lịch sử trước khi tiếp tục, không gửi lại yêu cầu.", "Booking retrieved. Review the history before proceeding. Do not resubmit."));
        } else if (!["CHECKED_IN", "CONFIRMED"].includes(current.status) || current.actualCheckOut) {
          setBlocked(true);
          setError(t("Đơn không còn cho phép gia hạn. Hãy kiểm tra lại trạng thái.", "The stay cannot be extended. Review its status."));
        } else {
          setError(invalidDate && !changed
            ? t("Chọn giờ trả sau giờ hiện tại và sau giờ trả đã đặt.", "Choose a checkout later than both now and the booked checkout.")
            : changed ? t("Giờ trả phòng vừa thay đổi. Hãy xem lại chi phí dự kiến trước khi xác nhận.", "Checkout time changed. Preview the new cost before confirming.")
            : t("Thông tin gia hạn đã thay đổi. Xem lại chi phí và các căn áp dụng.", "Extension details changed. Review the cost and rooms again."));
        }
      } catch (err) {
        if (!active()) return;
        const forbidden = [401, 403].includes((err as { response?: { status: number } }).response?.status ?? 0);
        setBlocked(forbidden);
        setError(forbidden ? denied : t("Chưa tải được đơn. Thử đọc lại, không gửi lại yêu cầu.", "Could not load booking. Retry lookup without resubmitting."));
      }
    };
    try {
      if (unknown || refresh) {
        await readCurrent();
      } else if (preview) {
        const { data } = await apiClient.post(url + "/preview", { newCheckOut: date });
        if (!active()) return;
        const result = data.data ?? data;
        if (result.reservationId !== stay.id || result.newCheckOut?.slice(0, 16) !== date
          || !result.oldCheckOut || !Array.isArray(result.rooms) || !Number.isFinite(result.newTotal)) throw new Error("Invalid preview");
        if (localTime(result.oldCheckOut) !== localTime(checkout)) {
          setError(t("Giờ trả đã thay đổi. Hãy xem chi phí mới bên dưới.", "Checkout changed. Review the new cost below."));
        }
        setCheckout(result.oldCheckOut);
        setQuote(result);
      } else {
        const payload = extend ? { newCheckOut: date, expectedPreview: quote }
          : { reason: reason.trim(), refundChannel: channel || undefined };
        await apiClient.patch(url, payload, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
        if (active()) done();
      }
    } catch (err) {
      if (!active()) return;
      const status = (err as { response?: { status?: number } }).response?.status;
      const code = getApiErrorCode(err);
      const message = getApiErrorMessage(err, "");
      setQuote(undefined);
      if (status === 401 || status === 403 || code === 5086) {
        setBlocked(true);
        setError(denied);
      } else if (!preview && (!status || status >= 500 || status === 408)) {
        setUnknown(true);
        setError(t("Chưa rõ kết quả. Kiểm tra lại đơn trước khi thao tác tiếp.", "Result unknown. Check this booking before proceeding."));
      } else {
        if (!preview) clearIdempotencyKey(scope);
        if (extend && (code === 5003 || /gia hạn đã thay đổi/i.test(message) || code === 5083)) {
          await readCurrent(code === 5003);
        } else if (code === 5011) {
          setError(t("Không đủ phòng trong thời gian này. Chọn giờ trả khác.", "No availability for this stay. Choose another checkout time."));
        } else if (preview && (!status || status >= 500 || status === 408)) {
          setError(t("Chưa tải được chi phí. Hãy thử xem lại.", "Cost unavailable. Retry the preview."));
        } else {
          setError(message || t("Vui lòng kiểm tra lại đơn.", "Please check the booking."));
        }
      }
    } finally {
      if (active()) setBusy(false);
    }
  };

  const disabled = extend ? !date || date <= checkout.slice(0, 16) : !reason.trim() || (needsChannel && !channel);
  return (
    <ViewportModal open onClose={onClose} busy={busy} labelledBy="stay-action-title" panelClassName="max-w-lg">
      <div className="space-y-4 overflow-y-auto p-5 text-sm text-[#0F2A43]">
        <h2 className="break-words text-xl font-bold" id="stay-action-title">
          {extend ? t("Gia hạn lưu trú", "Extend stay") : t("Từ chối xác nhận", "Decline booking")} · {stay.reservationCode}
        </h2>
        {extend ? <>
          <p>{t("Áp dụng cho tất cả căn chưa trả. Giờ khách sạn (GMT+7).", "Applies to all rooms not yet checked out. Hotel time (GMT+7).")}</p>
          <p>{t("Giờ trả hiện tại", "Current checkout")} · <strong>{localTime(checkout)}</strong></p>
          <label className="block font-semibold">{t("Giờ trả mới", "New checkout")}
            <input type="datetime-local" value={date} min={checkout.slice(0, 16)} disabled={busy || unknown || refresh || blocked}
              onChange={e => { setDate(e.target.value); setQuote(undefined); setError(""); }}
              className="mt-1 block min-h-11 w-full rounded-lg border px-3" />
          </label>
          {disabled && <p>{t("Chọn mốc trả muộn hơn giờ trả hiện tại.", "Select a later checkout time.")}</p>}
          {quote && <div aria-live="polite" className="space-y-2 rounded-lg bg-[#F1F0EA] p-3">
            <p>{t("Căn áp dụng", "Rooms")} · <strong>{quote.rooms.join(", ")}</strong></p>
            {[
              [t("Tổng cũ", "Previous total"), quote.oldTotal],
              [t("Chênh lệch tiền ở", "Stay adjustment"), quote.pricingDelta],
              [t("Chênh lệch dịch vụ", "Service adjustment"), quote.serviceDelta],
              [t("Tổng theo giờ trả mới", "Total at new checkout time"), quote.newTotal],
              [t("Đã thanh toán", "Paid"), quote.paid],
              [t("Còn dự kiến nếu ở đến giờ mới", "Estimated balance at new checkout"), quote.remaining],
            ].map(([name, amount]) => <p key={name} className="flex justify-between gap-2"><span>{name}</span><strong>{formatVND(Number(amount))}</strong></p>)}
            <p>{t("Gia hạn không tự thu tiền hay trả phòng. Khi trả phòng, hệ thống tính lại theo thời gian ở thực tế.", "No payment or checkout will be made. The final charge is calculated at checkout using the actual stay.")}</p>
          </div>}
        </> : <>
          <p>{t("Đơn sẽ bị hủy và phòng được giải phóng. Hệ thống sẽ gửi thông báo cho khách.", "The booking will be cancelled, the rooms released and the guest notified.")}</p>
          {needsChannel && <label className="block font-semibold">{t("Kênh hoàn", "Refund method")} · {formatVND(stay.paidAmount ?? 0)}
            <select className="mt-1 min-h-11 w-full rounded-lg border px-3" disabled={busy || unknown || refresh || blocked} value={channel} onChange={e => setChannel(e.target.value)}>
              <option value="">{t("Chọn kênh hoàn", "Select method")}</option>
              <option value="MANUAL_BANK_TRANSFER">{t("Chuyển khoản", "Bank transfer")}</option>
              <option value="CASH_AT_COUNTER">{t("Tiền mặt tại quầy", "Cash at reception")}</option>
            </select>
          </label>}
          <label className="block font-semibold">{t("Lý do từ chối", "Reason for declining")}
            <textarea required maxLength={255} value={reason} disabled={busy || unknown || refresh || blocked} onChange={e => setReason(e.target.value)} className="mt-1 w-full rounded-lg border p-3" />
          </label>
          <p>{t("Thao tác này không chi tiền.", "This action does not pay out funds.")}</p>
        </>}
        {error && <p role="alert" className="rounded-lg bg-rose-50 p-3 text-rose-800">{error}</p>}
        <div className="flex flex-wrap justify-end gap-2">
          <button type="button" disabled={busy} onClick={onClose} className="min-h-11 rounded-lg border px-4">{t("Đóng", "Close")}</button>
          <button type="button" disabled={busy || blocked || (!refresh && !unknown && disabled)} onClick={() => void submit()}
            className={`min-h-11 rounded-lg px-4 font-bold text-white disabled:opacity-50 ${extend ? "bg-[#0F2A43]" : "bg-rose-700"}`}>
            {busy ? t("Đang xử lý…", "Working…") : refresh ? t("Thử đọc lại", "Retry lookup") : unknown ? t("Kiểm tra đơn", "Check booking")
              : !extend ? t("Xác nhận từ chối", "Confirm decline") : quote ? t("Xác nhận gia hạn", "Confirm extension") : t("Xem chi phí", "Preview cost")}
          </button>
        </div>
      </div>
    </ViewportModal>
  );
}
