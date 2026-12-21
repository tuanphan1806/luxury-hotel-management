"use client";

import { useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorMessage } from "@/lib/api";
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
  const submit = async () => {
    if (busy) return;
    setError("");
    setBusy(true);
    const preview = extend && !quote;
    try {
      if (unknown) {
        const { data } = await apiClient.get(`/api/reservations/${stay.id}`);
        const current = data.data ?? data;
        if (extend && current.checkOut?.slice(0, 16) === date) done();
        else setError(t("Hãy đóng hộp thoại và kiểm tra trạng thái, lịch sử của đơn trước khi tiếp tục.", "Close and review the booking status and history before proceeding."));
      } else if (preview) {
        const { data } = await apiClient.post(url + "/preview", { newCheckOut: date });
        setQuote(data.data ?? data);
      } else {
        const payload = extend ? { newCheckOut: date, expectedPreview: quote }
          : { reason: reason.trim(), refundChannel: channel || undefined };
        await apiClient.patch(url, payload, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
        done();
      }
    } catch (err) {
      const status = (err as { response?: { status?: number } }).response?.status;
      if (!preview && (!status || status >= 500 || unknown)) {
        setUnknown(true);
        setError(t("Chưa rõ kết quả. Kiểm tra lại đơn trước khi thao tác tiếp.", "Result unknown. Check this booking before proceeding."));
      } else {
        if (!preview) clearIdempotencyKey(scope);
        setQuote(undefined);
        setError(getApiErrorMessage(err, t("Vui lòng kiểm tra lại đơn.", "Please check the booking.")));
      }
    } finally {
      setBusy(false);
    }
  };
  const disabled = extend ? !date || date <= stay.checkOut.slice(0, 16) : !reason.trim() || (needsChannel && !channel);
  return (
    <ViewportModal open onClose={onClose} busy={busy} labelledBy="stay-action-title" panelClassName="max-w-lg">
      <div className="space-y-4 overflow-y-auto p-5 text-sm text-[#0F2A43]">
        <h2 className="text-xl font-bold" id="stay-action-title">
          {extend ? t("Gia hạn lưu trú", "Extend stay") : t("Từ chối xác nhận", "Decline booking")} · {stay.reservationCode}
        </h2>
        {extend ? <>
          <p>{t("Áp dụng cho tất cả căn chưa trả. Giờ khách sạn (GMT+7).", "Applies to all rooms not yet checked out. Hotel time (GMT+7).")}</p>
          <p>{t("Giờ trả hiện tại", "Current checkout")} · <strong>{localTime(quote?.oldCheckOut ?? stay.checkOut)}</strong></p>
          <label className="block font-semibold">{t("Giờ trả mới", "New checkout")}
            <input type="datetime-local" value={date} min={stay.checkOut.slice(0, 16)} disabled={busy || unknown}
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
            <select className="mt-1 min-h-11 w-full rounded-lg border px-3" disabled={busy || unknown} value={channel} onChange={e => setChannel(e.target.value)}>
              <option value="">{t("Chọn kênh hoàn", "Select method")}</option>
              <option value="MANUAL_BANK_TRANSFER">{t("Chuyển khoản", "Bank transfer")}</option>
              <option value="CASH_AT_COUNTER">{t("Tiền mặt tại quầy", "Cash at reception")}</option>
            </select>
          </label>}
          <label className="block font-semibold">{t("Lý do từ chối", "Reason for declining")}
            <textarea required maxLength={255} value={reason} disabled={busy || unknown} onChange={e => setReason(e.target.value)} className="mt-1 w-full rounded-lg border p-3" />
          </label>
          <p>{t("Thao tác này không chi tiền.", "This action does not pay out funds.")}</p>
        </>}
        {error && <p role="alert" className="rounded-lg bg-rose-50 p-3 text-rose-800">{error}</p>}
        <div className="flex flex-wrap justify-end gap-2">
          <button type="button" disabled={busy} onClick={onClose} className="min-h-11 rounded-lg border px-4">{t("Đóng", "Close")}</button>
          <button type="button" disabled={busy || (!unknown && disabled)} onClick={() => void submit()}
            className={`min-h-11 rounded-lg px-4 font-bold text-white disabled:opacity-50 ${extend ? "bg-[#0F2A43]" : "bg-rose-700"}`}>
            {busy ? t("Đang xử lý…", "Working…") : unknown ? t("Kiểm tra đơn", "Check booking")
              : !extend ? t("Xác nhận từ chối", "Confirm decline") : quote ? t("Xác nhận gia hạn", "Confirm extension") : t("Xem chi phí", "Preview cost")}
          </button>
        </div>
      </div>
    </ViewportModal>
  );
}
