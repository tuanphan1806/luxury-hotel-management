"use client";

import { useMemo, useState } from "react";
import Button from "@/components/UI/Button";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorStatus, invalidateGetCache } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import { dirtyRoomsOnPlan, type RoomOperationalSource } from "@/lib/room-operational-state";

type Room = RoomOperationalSource & { id: number; version?: number };
type Props = {
  rooms: Room[];
  operatorScope: string;
  reload: () => Promise<Room[] | undefined>;
  notify: (message: string) => void;
};

export default function CleanAllRooms({ rooms, operatorScope, reload, notify }: Props) {
  const { localize } = useLanguage();
  const dirty = useMemo(() => dirtyRoomsOnPlan(rooms), [rooms]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const markAllClean = async () => {
    if (!dirty.length || busy) return;
    if (dirty.some(room => !Number.isSafeInteger(room.version))) {
      setError(localize("Thiếu phiên bản phòng. Hãy tải lại sơ đồ.", "Missing room version. Refresh the floor plan."));
      return;
    }
    const expected = dirty.map(({ id, version }) => ({ id, version }));
    const scope = `${operatorScope}:clean-all:${JSON.stringify(expected)}`;
    setBusy(true);
    setError("");
    try {
      const { data } = await apiClient.patch<{ updatedCount: number }>(
        "/api/rooms/cleaning-status/clean-all", { rooms: expected },
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } },
      );
      clearIdempotencyKey(scope);
      const current = await reload();
      const clean = new Set(current?.filter(room => room.cleaningStatus === "CLEAN").map(room => room.id));
      if (data.updatedCount !== expected.length || !expected.every(room => clean.has(room.id))) {
        setError(localize("Chưa xác minh được tình trạng mới của các phòng. Hãy tải lại sơ đồ.", "Could not verify the latest room states. Refresh the floor plan."));
        return;
      }
      notify(localize(`Đã chuyển ${data.updatedCount} phòng từ Bẩn sang Sạch.`, `Marked ${data.updatedCount} rooms as clean.`));
    } catch (cause) {
      invalidateGetCache("/api/rooms");
      await reload();
      setError(getApiErrorStatus(cause) === 409
        ? localize("Danh sách phòng bẩn đã thay đổi. Hãy kiểm tra lại sơ đồ.", "Dirty rooms changed. Review the floor plan.")
        : localize("Chưa xác minh được kết quả. Hãy kiểm tra sơ đồ trước khi thử lại.", "Could not verify the update. Check the floor plan before retrying."));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="flex grow flex-col gap-1 sm:grow-0">
      <Button variant="secondary" className="disabled:opacity-60"
        title={localize("Chuyển ngay tất cả phòng bẩn trên mọi tầng sang sạch, kể cả phòng ngoài bộ lọc.", "Immediately mark all dirty rooms on every floor clean, including rooms hidden by filters.")}
        loading={busy} loadingLabel={localize("Đang cập nhật…", "Updating…")}
        disabled={!dirty.length} onClick={markAllClean}>
        <svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" className="h-5 w-5 shrink-0">
          <path d="m2 12 5 5L17 7m-5 9 2 2 8-9" />
        </svg>
        {localize(`Đánh dấu sạch tất cả (${dirty.length})`, `Mark all clean (${dirty.length})`)}
      </Button>
      {error && <p role="alert" className="max-w-xs text-xs font-semibold text-rose-800">{error}</p>}
    </div>
  );
}
