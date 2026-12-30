"use client";

import { useState } from "react";
import Button from "@/components/UI/Button";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { isRoomSuspended, type RoomOperationalSource } from "@/lib/room-operational-state";

type Props = {
  room: RoomOperationalSource & { roomName: string; roomTypeName: string; roomTypeNameEn?: string };
  capacity: number;
  busy: boolean;
  stale: boolean;
  error: string;
  onClose: () => void;
  onConfirm: (reason: string) => void;
};

export default function RoomSaleDialog({ room, capacity, busy, stale, error, onClose, onConfirm }: Props) {
  const { localize } = useLanguage();
  const [reason, setReason] = useState("");
  const resuming = isRoomSuspended(room);
  const maintenance = room.status === "MAINTENANCE";
  const next = maintenance ? capacity : capacity + (resuming ? 1 : -1);
  const action = resuming ? localize("Kích hoạt lại", "Reactivate") : localize("Ngừng kinh doanh", "Suspend sales");
  const warning = stale
    ? localize("Thông tin phòng đã thay đổi. Hãy đóng hộp thoại và kiểm tra lại danh sách.", "Room details changed. Close this dialog and review the room list.")
    : error;

  return (
    <ViewportModal open onClose={onClose} labelledBy="sale-title" describedBy="sale-description" busy={busy} panelClassName="max-w-md">
      <form className="min-h-0 space-y-5 overflow-y-auto p-5 sm:p-6" onSubmit={(event) => {
        event.preventDefault();
        if (!busy && !stale) onConfirm(reason.trim());
      }}>
        <div>
          <p className="text-xs font-bold text-[#80632F]">{localize(room.roomTypeName, room.roomTypeNameEn)}</p>
          <h2 id="sale-title" className="mt-1 text-xl font-bold text-[#0F2A43]">
            {localize(`${action} phòng ${room.roomName}?`, `${resuming ? "Reactivate room" : "Suspend sales for room"} ${room.roomName}?`)}
          </h2>
        </div>
        <div id="sale-description" className="space-y-3 text-sm leading-6 text-[#425568]">
          {!stale && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-[#F1F0EA] px-3 py-2 font-semibold text-[#0F2A43]">
              <span>{localize("Số phòng kinh doanh cùng loại", "Rooms of this type in inventory")}</span>
              <strong className="tabular-nums">{capacity} → {next}</strong>
            </div>
          )}
          <p>{resuming
            ? maintenance
              ? localize("Phòng sẽ hiện lại trên sơ đồ và chỉ được đưa vào bán sau khi hoàn tất bảo trì.", "The room returns to the floor plan. Sales resume once maintenance is complete.")
              : localize("Phòng sẽ hiện lại trên sơ đồ và được tính vào số phòng có thể bán. Chỉ phòng trống và sạch mới được giao cho khách.", "The room returns to the floor plan and inventory. It must be vacant and clean before handover.")
            : localize("Phòng sẽ được ẩn khỏi sơ đồ và ngừng nhận khách. Toàn bộ lịch sử được giữ nguyên. Bạn có thể kích hoạt lại phòng trong mục Danh sách.", "The room will be hidden from the floor plan and cannot receive guests. All history is kept. Reactivate it in List view.")}</p>
        </div>
        <label className="block text-sm font-semibold text-[#0F2A43]">
          {localize("Lý do (không bắt buộc)", "Reason (optional)")}
          <textarea rows={2} maxLength={300} value={reason} disabled={busy || stale}
            onChange={(event) => setReason(event.target.value)}
            className="mt-2 block w-full resize-y rounded-lg border border-[#0F2A43]/20 p-3 font-normal outline-none focus-visible:ring-2 focus-visible:ring-[#B8944F]" />
        </label>
        {warning && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm font-semibold text-rose-800">{warning}</p>}
        <div className="flex flex-wrap justify-end gap-3">
          <Button variant="secondary" disabled={busy} onClick={onClose}>{stale ? localize("Đóng", "Close") : localize("Hủy", "Cancel")}</Button>
          {!stale && <Button type="submit" loading={busy} loadingLabel={localize("Đang lưu…", "Saving…")}>{action}</Button>}
        </div>
      </form>
    </ViewportModal>
  );
}
