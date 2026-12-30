"use client";

import axios from "axios";
import React, { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useRouter } from "next/navigation";
import { apiClient } from "@/lib/api";
import Toast from "@/components/UI/Toast";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import DateTimeField from "@/components/forms/DateTimeField";
import ProgressiveImage from "@/components/UI/ProgressiveImage";
import GuestPageHero from "@/components/guest/GuestPageHero";
import ReservationRoomQuickViewModal, { type ReservationRoomQuickViewItem } from "@/components/guest/ReservationRoomQuickViewModal";
import { GALLERY_HERO_IMAGES } from "@/constants/content";
import { getPublicRoomTypes } from "@/lib/public-catalog";
import { BACKEND_RECOVERY_WINDOW_MS, nextBackendReadySignal, retryAfterMs } from "@/lib/backend-readiness";
import { getRoomGalleryImages } from "@/lib/room-gallery";
import { calculateSelectedGuestCapacity, normalizeGuestCapacity } from "@/lib/guest-capacity";
import { RoomRateCompact } from "@/components/guest/RoomRateDisplay";
import { MAX_STAY_DAYS } from "@/lib/stay-window";
import {
  getStaySearchValidationIssue,
  type StaySearchValidationIssue,
} from "@/lib/reservation-search-validation";

type ReservationRoomOption = ReservationRoomQuickViewItem;

interface AvailabilityRoomOption {
  roomTypeId: number;
  roomTypeName: string;
  roomTypeNameEn?: string;
  description?: string;
  descriptionEn?: string;
  imageUrl?: string;
  imageUrls?: string[];
  firstBlockMinutes?: number;
  firstBlockPrice?: number;
  overnightPrice?: number;
  dailyPrice?: number;
  estimatedPricePerRoom?: number;
  estimatedPackage?: "HOURLY" | "OVERNIGHT" | "DAILY";
  totalHours?: number;
  includedGuestsPerRoom?: number;
  maxGuestsPerRoom?: number;
  extraGuestPrice?: number;
  availableRooms: number;
}

interface RoomTypeFacilityOption {
  id?: number;
  facilityName?: string;
  facilityNameEn?: string;
  imageUrl?: string;
  imageUrls?: string[];
  type?: string;
}

interface RoomTypeCatalogOption {
  id: number;
  includedGuests?: number;
  maxGuests?: number;
  imageUrl?: string;
  imageUrls?: string[];
  overnightPrice?: number;
  dailyPrice?: number;
  facilities?: RoomTypeFacilityOption[];
}

const mapAvailabilityOptions = (
  data: AvailabilityRoomOption[],
  catalog: RoomTypeCatalogOption[] = [],
): ReservationRoomOption[] => {
  const catalogById = new Map(catalog.map((room) => [Number(room.id), room]));
  return data.map((room) => {
    const catalogRoom = catalogById.get(Number(room.roomTypeId));
    return {
      id: room.roomTypeId,
      typeName: room.roomTypeName,
      typeNameEn: room.roomTypeNameEn,
      description: room.description,
      descriptionEn: room.descriptionEn,
      imageUrl: room.imageUrls?.[0] || catalogRoom?.imageUrls?.[0] || room.imageUrl || catalogRoom?.imageUrl,
      gallery: getRoomGalleryImages(
        room.roomTypeName,
        room.roomTypeNameEn,
        room.imageUrl || catalogRoom?.imageUrl,
        room.imageUrls?.length ? room.imageUrls : catalogRoom?.imageUrls,
      ),
      firstBlockMinutes: room.firstBlockMinutes,
      firstBlockPrice: room.firstBlockPrice,
      overnightPrice: room.overnightPrice ?? catalogRoom?.overnightPrice,
      dailyPrice: room.dailyPrice ?? catalogRoom?.dailyPrice,
      estimatedPricePerRoom: room.estimatedPricePerRoom,
      estimatedPackage: room.estimatedPackage,
      totalHours: room.totalHours,
      includedGuestsPerRoom: room.includedGuestsPerRoom ?? catalogRoom?.includedGuests,
      maxGuestsPerRoom: room.maxGuestsPerRoom ?? catalogRoom?.maxGuests,
      extraGuestPrice: room.extraGuestPrice,
      availableRooms: room.availableRooms,
      facilities: catalogRoom?.facilities ?? [],
    };
  });
};

class AvailabilityStartupPage extends Error {}

const loadAvailabilityOptions = async (
  checkIn: string,
  checkOut: string,
  signal?: AbortSignal,
) => {
  const response = await apiClient.get<{ success?: boolean; data: AvailabilityRoomOption[] }>("/api/reservations/availability", {
    params: { checkIn, checkOut },
    signal,
    timeout: 20_000,
  });
  if (typeof response.data === "string" && String(response.headers["content-type"]).includes("text/html")) {
    throw new AvailabilityStartupPage("Received a startup page while loading availability");
  }
  if (response.data?.success === false || !Array.isArray(response.data?.data)
    || !response.data.data.every((room) => room && Number.isSafeInteger(room.roomTypeId) && room.roomTypeName
      && Number.isSafeInteger(room.availableRooms) && room.availableRooms >= 0)) {
    throw new Error("Invalid availability response");
  }
  return response.data.data.filter((room) => room.availableRooms > 0);
};

function availabilityRetryDelay(error: unknown): number | null {
  if (error instanceof AvailabilityStartupPage) return 0;
  if (!axios.isAxiosError(error) || axios.isCancel(error)) return null;
  if (!error.response) return 0;
  if (![408, 425, 429, 502, 503, 504].includes(error.response.status)) return null;
  return retryAfterMs(error.response.headers["retry-after"]);
}

const formatDateTimeLocal = (date: Date) => {
  const offset = date.getTimezoneOffset() * 60_000;
  return new Date(date.getTime() - offset).toISOString().slice(0, 16);
};

const formatVND = (value?: number) =>
  typeof value === "number"
    ? value.toLocaleString("vi-VN", { style: "currency", currency: "VND", maximumFractionDigits: 0 })
    : "Liên hệ";

const suitableGuestCount = (room: {
  includedGuestsPerRoom?: number;
  maxGuestsPerRoom?: number;
}) => normalizeGuestCapacity(
  room.includedGuestsPerRoom,
  normalizeGuestCapacity(room.maxGuestsPerRoom),
);

export default function ReservationPage() {
  const { locale, localize } = useLanguage();
  const router = useRouter();
  const [checkIn, setCheckIn] = useState("");
  const [checkOut, setCheckOut] = useState("");
  const [adults, setAdults] = useState("2");
  const [childrenCount, setChildrenCount] = useState("0");
  const [availableRooms, setAvailableRooms] = useState<AvailabilityRoomOption[]>([]);
  const [catalog, setCatalog] = useState<RoomTypeCatalogOption[]>([]);
  const rooms = useMemo(() => mapAvailabilityOptions(availableRooms, catalog), [availableRooms, catalog]);
  const [selectedRooms, setSelectedRooms] = useState<Record<number, number>>({});
  const [isLoading, setIsLoading] = useState(true);
  const [isFormReady, setIsFormReady] = useState(false);
  const [didRestoreInvalidQuery, setDidRestoreInvalidQuery] = useState(false);
  const [hasSearched, setHasSearched] = useState(false);
  const [loadedAvailabilityKey, setLoadedAvailabilityKey] = useState("");
  const [failedAvailabilityKey, setFailedAvailabilityKey] = useState("");
  const [preferredRoomTypeId, setPreferredRoomTypeId] = useState<number | null>(null);
  const [previewRoomId, setPreviewRoomId] = useState<number | null>(null);
  const previewRoom = rooms.find((room) => room.id === previewRoomId) ?? null;
  const [toast, setToast] = useState<{ message: string; type: "success" | "error" | "info" } | null>(null);
  const resultsRef = useRef<HTMLElement>(null);
  const summaryRef = useRef<HTMLDivElement>(null);
  const manualSearchKey = useRef<string | null>(null);
  const [manualSearchCount, setManualSearchCount] = useState(0);

  useEffect(() => {
    let active = true;
    getPublicRoomTypes<RoomTypeCatalogOption>().then((data) => {
      if (active) setCatalog(data);
    }).catch(() => { /* The date-specific response can be used on its own. */ });
    return () => { active = false; };
  }, []);

  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    const defaultCheckIn = new Date();
    defaultCheckIn.setSeconds(0, 0);
    defaultCheckIn.setMinutes(defaultCheckIn.getMinutes() + 30);
    const defaultCheckOut = new Date(defaultCheckIn);
    defaultCheckOut.setHours(defaultCheckOut.getHours() + 2);
    const requestedCheckIn = params.get("checkIn")?.trim() || "";
    const requestedCheckOut = params.get("checkOut")?.trim() || "";
    const requestedAdults = params.get("adults")?.trim() || "";
    const requestedChildren = params.get("children")?.trim() || "";
    const isDateTimeLocal = (value: string) => /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value)
      && !Number.isNaN(new Date(value).getTime());
    const initialCheckIn = isDateTimeLocal(requestedCheckIn)
      ? requestedCheckIn : formatDateTimeLocal(defaultCheckIn);
    const initialCheckOut = isDateTimeLocal(requestedCheckOut)
      ? requestedCheckOut : formatDateTimeLocal(defaultCheckOut);
    const initialAdults = /^\d{1,2}$/.test(requestedAdults) && Number(requestedAdults) >= 1 && Number(requestedAdults) <= 12
      ? requestedAdults : "2";
    const initialChildren = /^\d{1,2}$/.test(requestedChildren) && Number(requestedChildren) <= 8
      ? requestedChildren : "0";
    const requestedRoomType = Number(params.get("roomTypeId"));
    const preferredId = Number.isFinite(requestedRoomType) && requestedRoomType > 0
      ? requestedRoomType : null;

    setCheckIn(initialCheckIn);
    setCheckOut(initialCheckOut);
    setAdults(initialAdults);
    setChildrenCount(initialChildren);
    setPreferredRoomTypeId(preferredId);
    setDidRestoreInvalidQuery(
      Boolean(
        (requestedCheckIn && !isDateTimeLocal(requestedCheckIn))
        || (requestedCheckOut && !isDateTimeLocal(requestedCheckOut)),
      ),
    );
    setIsLoading(false);
    setIsFormReady(true);
  }, []);

  useEffect(() => {
    if (!didRestoreInvalidQuery) return;
    setToast({
      message: localize(
        "Thời gian trong liên kết không hợp lệ nên hệ thống đã khôi phục thời gian mặc định. Vui lòng kiểm tra lại.",
        "The stay time in this link was invalid, so the default time was restored. Please review it.",
      ),
      type: "error",
    });
  }, [didRestoreInvalidQuery, localize]);

  const totalGuests = useMemo(() => Number(adults || 0) + Number(childrenCount || 0), [adults, childrenCount]);
  const stayValidationIssue = useMemo(
    () => getStaySearchValidationIssue(checkIn, checkOut, totalGuests),
    [checkIn, checkOut, totalGuests],
  );
  const getStayValidationMessage = (issue: StaySearchValidationIssue) => {
    switch (issue) {
      case "MISSING":
        return localize("Vui lòng chọn thời gian nhận và trả phòng.", "Please select check-in and check-out times.");
      case "INVALID":
        return localize("Ngày hoặc giờ chưa đúng định dạng.", "The date or time format is invalid.");
      case "CHECK_IN_NOT_FUTURE":
        return localize("Thời gian nhận phòng phải sau thời điểm hiện tại.", "Check-in must be after the current time.");
      case "CHECK_OUT_NOT_AFTER_CHECK_IN":
        return localize("Thời gian trả phòng phải sau thời gian nhận phòng.", "Check-out must be after check-in.");
      case "STAY_TOO_LONG":
        return localize(
          `Một đơn chỉ hỗ trợ tối đa ${MAX_STAY_DAYS} ngày. Vui lòng chia kỳ lưu trú hoặc liên hệ khách sạn.`,
          `A booking supports up to ${MAX_STAY_DAYS} days. Split the stay or contact the hotel.`,
        );
      case "NO_GUESTS":
        return localize("Số khách phải từ 1 người trở lên.", "At least one guest is required.");
    }
  };
  const currentAvailabilityKey = useMemo(
    () => `${checkIn}|${checkOut}|${totalGuests}`,
    [checkIn, checkOut, totalGuests],
  );
  const selectedRoomBreakdown = useMemo(
    () => rooms
      .map((room) => ({ room, quantity: selectedRooms[room.id] || 0 }))
      .filter(({ quantity }) => quantity > 0),
    [rooms, selectedRooms],
  );
  const selectedRoomTotal = useMemo(
    () => selectedRoomBreakdown.reduce((sum, item) => sum + item.quantity, 0),
    [selectedRoomBreakdown],
  );
  const selectedEstimatedRoomTotal = useMemo(
    () => selectedRoomBreakdown.reduce(
      (sum, { room, quantity }) => sum + Number(room.estimatedPricePerRoom ?? 0) * quantity,
      0,
    ),
    [selectedRoomBreakdown],
  );
  const hasCompleteSelectedEstimate = selectedRoomBreakdown.length > 0
    && selectedRoomBreakdown.every(({ room }) => typeof room.estimatedPricePerRoom === "number");
  const selectedGuestCapacity = useMemo(
    () => calculateSelectedGuestCapacity(selectedRoomBreakdown.map(({ room, quantity }) => ({
      quantity,
      maxGuestsPerRoom: room.maxGuestsPerRoom,
    }))),
    [selectedRoomBreakdown],
  );
  const hasEnoughGuestCapacity = selectedGuestCapacity >= totalGuests;
  const hasCurrentAvailability = !isLoading
    && loadedAvailabilityKey !== ""
    && loadedAvailabilityKey === currentAvailabilityKey;
  const showSummary = hasCurrentAvailability && selectedRoomBreakdown.length > 0;

  useLayoutEffect(() => {
    const results = resultsRef.current;
    const summary = summaryRef.current;
    if (!results || !summary) return;

    // The first selection can mount the summary over an already focused field.
    // Move the page only by the overlap, leaving focus on the same room.
    const revealQuantity = () => {
      const field = document.activeElement;
      if (!(field instanceof HTMLSelectElement) || !results.contains(field)) return;
      const box = field.getBoundingClientRect();
      const bar = summary.getBoundingClientRect();
      if (box.bottom > bar.top && box.top < bar.bottom) {
        window.scrollBy({ top: box.bottom - bar.top + 12, behavior: "instant" });
      }
    };

    // Reserve the middle of the screen for the focused control, its outline and
    // the bottom inset. More room types or larger text can make the summary taller.
    const measure = () => {
      const height = summary.offsetHeight;
      const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
      const sticky = height + 3.5 * rem <= window.innerHeight / 2;
      summary.style.position = sticky ? "" : "static";
      results.style.setProperty("--summary-height", sticky ? `${height}px` : "0px");
      if (sticky) revealQuantity();
    };
    const resize = new ResizeObserver(measure);
    resize.observe(summary);
    measure();
    window.addEventListener("resize", measure);
    results.addEventListener("focusin", revealQuantity);
    return () => {
      resize.disconnect();
      window.removeEventListener("resize", measure);
      results.removeEventListener("focusin", revealQuantity);
      results.style.removeProperty("--summary-height");
    };
  }, [showSummary]);

  useLayoutEffect(() => {
    const results = resultsRef.current;
    if (!results || !rooms.length) return;
    const targets = results.querySelectorAll("select, .reservation-estimate, [data-stay-summary]");
    let observer: IntersectionObserver;
    // Watch only the bottom-right corner occupied by chat and Back to top.
    // No per-card layout reads during scrolling, even with a long room list.
    const watchCorner = () => {
      observer?.disconnect();
      const corner = 11 * parseFloat(getComputedStyle(document.documentElement).fontSize);
      const top = Math.max(0, window.innerHeight - corner);
      const left = Math.max(0, document.documentElement.clientWidth - corner);
      const overlapping = new Set<Element>();
      observer = new IntersectionObserver(entries => {
        for (const entry of entries) {
          if (entry.isIntersecting) overlapping.add(entry.target);
          else overlapping.delete(entry.target);
        }
        results.toggleAttribute("data-keep-clear", overlapping.size > 0);
      }, { rootMargin: `-${top}px 0px 0px -${left}px` });
      targets.forEach(target => observer.observe(target));
    };
    watchCorner();
    window.addEventListener("resize", watchCorner);
    return () => {
      observer.disconnect();
      window.removeEventListener("resize", watchCorner);
      results.removeAttribute("data-keep-clear");
    };
  }, [rooms, showSummary]);

  useEffect(() => {
    if (!isFormReady) return;
    const manual = manualSearchKey.current === currentAvailabilityKey;
    manualSearchKey.current = null;
    const valid = stayValidationIssue === null;
    setHasSearched(valid);
    setIsLoading(valid);
    setLoadedAvailabilityKey("");
    setFailedAvailabilityKey("");
    setAvailableRooms([]);
    setSelectedRooms({});
    setPreviewRoomId(null);
    if (!valid) return;
    setToast(null);

    const controller = new AbortController();
    const deadline = Date.now() + BACKEND_RECOVERY_WINDOW_MS;
    let retryTimer: number | undefined;
    async function search(retryOnWake: boolean) {
      if (controller.signal.aborted) return;
      const ready = nextBackendReadySignal();
      setIsLoading(true);
      setFailedAvailabilityKey("");
      try {
        const options = await loadAvailabilityOptions(`${checkIn}:00`, `${checkOut}:00`, controller.signal);
        if (controller.signal.aborted) return;
        setAvailableRooms(options);
        setLoadedAvailabilityKey(currentAvailabilityKey);
        const preferred = options.find((room) => room.roomTypeId === preferredRoomTypeId);
        if (preferred && Number(preferred.availableRooms) > 0) setSelectedRooms({ [preferred.roomTypeId]: 1 });
        if (manual) window.requestAnimationFrame(() => {
          if (!controller.signal.aborted) resultsRef.current?.scrollIntoView({ behavior: "smooth", block: "start" });
        });
      } catch (error) {
        if (controller.signal.aborted) return;
        setFailedAvailabilityKey(currentAvailabilityKey);
        const delay = availabilityRetryDelay(error);
        if (!retryOnWake || delay === null) return;
        const notBefore = Date.now() + delay;
        if (notBefore >= deadline) return;
        const retryAfterWake = () => {
          retryTimer = window.setTimeout(() => {
            if (!controller.signal.aborted && Date.now() < deadline) void search(false);
          }, Math.max(0, notBefore - Date.now()));
        };
        if (ready.aborted) retryAfterWake();
        else ready.addEventListener("abort", retryAfterWake, { once: true, signal: controller.signal });
      } finally {
        if (!controller.signal.aborted) setIsLoading(false);
      }
    }
    const timer = window.setTimeout(() => void search(true), manual ? 0 : 700);
    return () => {
      window.clearTimeout(timer);
      window.clearTimeout(retryTimer);
      controller.abort();
    };
  }, [checkIn, checkOut, currentAvailabilityKey, isFormReady, manualSearchCount, preferredRoomTypeId, stayValidationIssue]);

  const validateDates = () => {
    const issue = getStaySearchValidationIssue(checkIn, checkOut, totalGuests);
    if (issue) {
      setToast({ message: getStayValidationMessage(issue), type: "error" });
      return false;
    }

    return true;
  };

  const handleSearch = (event?: React.FormEvent) => {
    event?.preventDefault();
    if (!validateDates()) return;
    manualSearchKey.current = currentAvailabilityKey;
    setManualSearchCount((count) => count + 1);
  };

  const updateQuantity = (room: ReservationRoomOption, quantity: number) => {
    const safeQuantity = Math.max(0, Math.min(quantity, room.availableRooms ?? 0));
    setSelectedRooms((current) => {
      const next = { ...current };
      if (safeQuantity === 0) delete next[room.id];
      else next[room.id] = safeQuantity;
      return next;
    });
  };

  const continueBooking = () => {
    if (!validateDates()) return;
    if (!hasCurrentAvailability) {
      setToast({
        message: localize(
          "Vui lòng chờ hệ thống cập nhật phòng trống cho thời gian hiện tại.",
          "Wait for availability to refresh for the current stay time.",
        ),
        type: "info",
      });
      return;
    }
    const roomTypes = Object.entries(selectedRooms)
      .filter(([, quantity]) => quantity > 0)
      .map(([id, quantity]) => `${id}:${quantity}`)
      .join(",");
    if (!roomTypes) {
      setToast({ message: "Vui lòng chọn ít nhất một loại phòng.", type: "error" });
      return;
    }
    if (!hasEnoughGuestCapacity) {
      const missingGuests = totalGuests - selectedGuestCapacity;
      setToast({
        message: localize(
          `Các phòng đã chọn còn thiếu sức chứa cho ${missingGuests} khách. Vui lòng tăng số phòng hoặc chọn thêm hạng phòng.`,
          `The selected rooms are short of capacity for ${missingGuests} guest${missingGuests === 1 ? "" : "s"}. Add rooms or another room type.`,
        ),
        type: "error",
      });
      return;
    }
    const params = new URLSearchParams({
      roomTypes,
      checkIn,
      checkOut,
      adults,
      children: childrenCount,
    });
    router.push(`/booking?${params.toString()}`);
  };

  return (
    <div className="min-h-screen bg-[#F1F0EA] text-[#0F2A43]">
      <GuestPageHero
        imageSrc={GALLERY_HERO_IMAGES.reservation}
        imageAlt={localize("Sảnh đón khách tại Luxury Hotel", "Luxury Hotel guest lobby")}
        eyebrow={localize("Đặt phòng trực tuyến", "Direct reservation")}
        title={localize("Đặt phòng phù hợp với kỳ nghỉ của bạn.", "Build the right reservation for your stay.")}
        description={localize("Chọn thời gian, số khách và số lượng từng hạng phòng. Lựa chọn được giữ nguyên khi bạn sang bước thanh toán.", "Choose your stay time, guests, and quantity for each room type. Your selections carry into payment.")}
        actions={(
          <ol className="grid w-full max-w-2xl gap-2 text-left sm:grid-cols-3" aria-label={localize("Ba bước đặt phòng", "Three booking steps")}>
            {(
              locale === "vi"
                ? [["01", "Chọn thời gian"], ["02", "Xem phòng trống"], ["03", "Chọn hạng phòng"]]
                : [["01", "Choose stay time"], ["02", "View availability"], ["03", "Select room types"]]
            ).map(([step, title]) => (
              <li key={step} className="flex min-h-14 items-center gap-3 rounded-xl border border-white/22 bg-[#091E30]/52 px-4 py-3 text-white shadow-[0_10px_26px_rgba(9,30,48,0.18)] backdrop-blur-sm">
                <span className="font-serif text-xl font-bold text-[#E4C77F]" aria-hidden="true">{step}</span>
                <strong className="min-w-0 text-sm font-bold leading-5 text-white">{title}</strong>
              </li>
            ))}
          </ol>
        )}
        contentClassName="-translate-y-3 md:-translate-y-4"
      />

      <section className="relative z-20 mx-auto -mt-16 max-w-6xl px-5 md:-mt-20 md:px-10">
        <form onSubmit={handleSearch} className="reservation-search rounded-[1.75rem] border border-[#0F2A43]/14 bg-[#EAE2D2] p-5 shadow-[0_24px_70px_rgba(15,42,67,0.16)] md:p-7">
          <div className="grid gap-5 lg:grid-cols-2 lg:gap-6">
            <DateTimeField
              label={localize("Nhận phòng", "Check-in")}
              value={checkIn}
              onValueChange={setCheckIn}
            />
            <DateTimeField
              label={localize("Trả phòng", "Check-out")}
              value={checkOut}
              min={checkIn || undefined}
              onValueChange={setCheckOut}
            />
          </div>
          {isFormReady && stayValidationIssue && (
            <p role="alert" className="mt-3 rounded-xl border border-rose-200 bg-rose-50 px-4 py-3 text-sm font-semibold text-rose-800">
              {getStayValidationMessage(stayValidationIssue)}
            </p>
          )}

          <div className="mt-6 grid gap-4 border-t border-[#0F2A43]/12 pt-5 sm:grid-cols-2 lg:grid-cols-[0.8fr_0.8fr_0.7fr_auto] lg:items-end">
            <label className="grid gap-2 text-sm font-semibold text-[#66727C]">
              {localize("Người lớn", "Adults")}
              <select
                value={adults}
                onChange={(event) => setAdults(event.target.value)}
                className="min-h-12 rounded-xl border border-[#0F2A43]/14 bg-[#FBFAF6] px-4 text-sm font-bold tabular-nums outline-none transition focus:border-[#B8944F] focus:ring-4 focus:ring-[#B8944F]/15"
              >
                {Array.from({ length: 12 }, (_, index) => index + 1).map((value) => <option key={value} value={value}>{value}</option>)}
              </select>
            </label>
            <label className="grid gap-2 text-sm font-semibold text-[#66727C]">
              {localize("Trẻ em", "Children")}
              <select
                value={childrenCount}
                onChange={(event) => setChildrenCount(event.target.value)}
                className="min-h-12 rounded-xl border border-[#0F2A43]/14 bg-[#FBFAF6] px-4 text-sm font-bold tabular-nums outline-none transition focus:border-[#B8944F] focus:ring-4 focus:ring-[#B8944F]/15"
              >
                {Array.from({ length: 9 }, (_, index) => index).map((value) => <option key={value} value={value}>{value}</option>)}
              </select>
            </label>
            <div className="flex min-h-12 items-center justify-between rounded-xl border border-[#0F2A43]/10 bg-[#E5EEE9] px-4 lg:block lg:py-2 [.hotel-dark-mode_&]:bg-[var(--hotel-surface)]">
              <span className="text-xs font-semibold text-[#66727C]">{localize("Tổng số khách", "Total guests")}</span>
              <strong className="text-lg font-bold tabular-nums text-[#0F2A43] lg:mt-0.5 lg:block">{totalGuests}</strong>
            </div>
            <button
              type="submit"
              disabled={isLoading}
              aria-busy={isLoading}
              className="inline-flex min-h-12 items-center justify-center gap-2 rounded-xl bg-[#0F2A43] px-7 text-sm font-bold text-white transition hover:bg-[#091E30] active:translate-y-px disabled:cursor-wait disabled:opacity-70 disabled:hover:bg-[#0F2A43] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#B8944F] focus-visible:ring-offset-2 focus-visible:ring-offset-[#EAE2D2]"
            >
              {isLoading && <span aria-hidden="true" className="h-4 w-4 animate-spin rounded-full border-2 border-white/35 border-t-white" />}
              {isLoading
                ? localize("Đang kiểm tra", "Checking")
                : localize("Kiểm tra", "Check")}
            </button>
          </div>
        </form>
      </section>

      <section id="availability-results" ref={resultsRef} className="deferred-section mx-auto max-w-7xl scroll-mt-24 px-6 py-20 md:px-10">
        <div className="mb-10 flex flex-col justify-between gap-4 md:flex-row md:items-end">
          <div>
            <p className="mb-4 text-xs font-bold uppercase tracking-[0.25em] text-[#80632F]">
              {hasSearched ? localize("Lựa chọn còn trống", "Available choices") : localize("Loại phòng", "Room types")}
            </p>
            <h2 className="font-serif text-4xl font-bold text-[#0F2A43] md:text-5xl">
              {localize("Chọn phòng phù hợp", "Choose the right rooms")}
            </h2>
          </div>
          <p className="text-sm font-semibold text-[#66727C]">{totalGuests} {localize("khách", "guests")}</p>
        </div>

        {hasSearched && !isLoading && failedAvailabilityKey === currentAvailabilityKey ? (
          <div role="alert" className="rounded-[1.5rem] border border-[#0F2A43]/16 bg-white px-6 py-10 text-center">
            <p className="font-semibold text-[#0F2A43]">{localize("Chưa kiểm tra được phòng trống cho thời gian bạn chọn.", "We could not check availability for your selected dates.")}</p>
            <button type="button" onClick={() => void handleSearch()} className="mt-4 min-h-11 rounded-lg bg-[#0F2A43] px-6 font-bold text-white">
              {localize("Thử lại", "Try again")}
            </button>
          </div>
        ) : isLoading || (hasSearched && !hasCurrentAvailability) ? (
          <div className="motion-stagger grid gap-6 md:grid-cols-2 xl:grid-cols-3">
            {[0, 1, 2].map((item) => (
              <div key={item} className="overflow-hidden rounded-[2rem] bg-white shadow-sm">
                <div className="skeleton-surface aspect-[16/11]" />
                <div className="space-y-4 p-6">
                  <div className="skeleton-surface h-5 w-2/3" />
                  <div className="skeleton-surface h-4 w-full" />
                  <div className="skeleton-surface h-12 w-full rounded-[1.25rem]" />
                </div>
              </div>
            ))}
          </div>
        ) : !hasSearched ? (
          <div className="rounded-[1.5rem] border border-dashed border-[#0F2A43]/16 bg-white/55 px-6 py-10 text-center text-sm font-semibold text-[#66727C]">
            {localize("Chọn thời gian nhận và trả phòng hợp lệ để xem phòng còn trống.", "Choose valid check-in and check-out times to see available rooms.")}
          </div>
        ) : rooms.length === 0 ? (
          <div className="rounded-[2rem] border border-[#0F2A43]/10 bg-white px-6 py-16 text-center">
            <h3 className="font-serif text-3xl font-bold text-[#0F2A43]">{localize("Chưa có phòng phù hợp", "No suitable rooms found")}</h3>
            <p className="mt-3 text-sm text-[#66727C]">{localize("Thử đổi ngày hoặc giờ lưu trú để tìm phòng trống.", "Try different dates or times to find an available room.")}</p>
          </div>
        ) : (
          <div className="grid gap-6 md:grid-cols-2 xl:grid-cols-3">
            {rooms.map((room) => (
              <article key={room.id} className={`group flex h-full flex-col overflow-hidden rounded-[2rem] bg-white shadow-sm ring-offset-4 transition duration-300 hover:-translate-y-1 hover:shadow-xl ${selectedRooms[room.id] ? "ring-2 ring-[#B8944F]" : ""}`}>
                <button
                  type="button"
                  aria-haspopup="dialog"
                  aria-label={localize(`Xem nhanh ${room.typeName}`, `Quick view for ${room.typeNameEn || room.typeName}`)}
                  onClick={() => setPreviewRoomId(room.id)}
                  className="flex flex-1 flex-col text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[#B8944F]"
                >
                <div className="relative aspect-[16/11] overflow-hidden rounded-[2rem] bg-[#E5E9ED]">
                  {room.imageUrl ? (
                    <ProgressiveImage
                      src={room.imageUrl}
                      alt={localize(room.typeName, room.typeNameEn)}
                      fill
                      sizes="(min-width: 1280px) 33vw, (min-width: 768px) 50vw, 100vw"
                      className="object-cover group-hover:scale-105"
                    />
                  ) : (
                    <div className="flex h-full w-full items-center justify-center text-sm font-semibold text-[#66727C]">{localize("Chưa có ảnh", "No image")}</div>
                  )}
                  {room.estimatedPricePerRoom != null && room.estimatedPackage && <RoomRateCompact
                    rate={room}
                    display="stay-estimate"
                    className="reservation-estimate absolute right-4 top-4 [.hotel-dark-mode_&]:bg-[var(--hotel-surface)]"
                  />}
                </div>
                <div className="flex flex-1 flex-col px-6 pb-4 pt-6">
                  <div className="flex items-start justify-between gap-4">
                    <h3 className="font-serif text-2xl font-bold text-[#0F2A43]">{localize(room.typeName, room.typeNameEn)}</h3>
                    {typeof room.availableRooms === "number" && (
                      <span className="rounded-full bg-[#EAE2D2] px-3 py-1 text-[10px] font-bold uppercase tracking-[0.14em] text-[#80632F]">
                        {localize(`Còn ${room.availableRooms}`, `${room.availableRooms} left`)}
                      </span>
                    )}
                  </div>
                  <p className="mt-3 line-clamp-3 text-sm font-light leading-7 text-[#66727C]">
                    {localize(room.description, room.descriptionEn) || localize("Không gian nghỉ dưỡng yên tĩnh với đầy đủ tiện nghi cần thiết cho chuyến đi.", "A calm room with the essential facilities for your stay.")}
                  </p>
                  <div className="mt-3 text-xs font-bold leading-5 text-[#0F2A43]">
                    <p>{localize(
                      `Phù hợp ${suitableGuestCount(room)} khách / phòng`,
                      `Suitable for ${suitableGuestCount(room)} guests / room`,
                    )}</p>
                    {normalizeGuestCapacity(room.maxGuestsPerRoom) > suitableGuestCount(room) && (
                      <p className="font-semibold text-[#80632F]">{localize(
                        `Tối đa ${normalizeGuestCapacity(room.maxGuestsPerRoom)} · từ khách thứ ${suitableGuestCount(room) + 1} phụ thu ${formatVND(room.extraGuestPrice)}/người/mỗi chu kỳ lưu trú`,
                        `Maximum ${normalizeGuestCapacity(room.maxGuestsPerRoom)} · from guest ${suitableGuestCount(room) + 1}, ${formatVND(room.extraGuestPrice)}/person/stay cycle`,
                      )}</p>
                    )}
                  </div>
                  <span className="mt-5 inline-flex items-center gap-2 text-xs font-bold uppercase tracking-[0.16em] text-[#80632F]">
                    {localize("Xem nhanh chi tiết", "Quick view")} <span aria-hidden="true" className="text-base transition group-hover:translate-x-1">→</span>
                  </span>
                </div>
                </button>
                <div className="mx-6 mb-6 mt-auto flex items-center justify-between gap-4 rounded-[1.5rem] bg-[#F0EADF] p-3">
                    <span className="text-xs font-bold uppercase tracking-[0.14em] text-[#66727C]">{localize("Số phòng", "Rooms")}</span>
                    <select
                      aria-label={localize(`Số phòng ${room.typeName}`, `Rooms for ${room.typeNameEn || room.typeName}`)}
                      value={selectedRooms[room.id] || 0}
                      disabled={!hasCurrentAvailability}
                      onChange={(event) => updateQuantity(room, Number(event.target.value))}
                      className="h-11 w-20 scroll-mt-28 scroll-mb-[calc(var(--summary-height,0px)+7rem)] rounded-xl border border-[#0F2A43]/10 bg-white px-3 text-center font-bold outline-none focus:border-[#B8944F]"
                    >
                      {Array.from({ length: Math.min(room.availableRooms ?? 0, 20) + 1 }, (_, index) => index).map((value) => <option key={value} value={value}>{value}</option>)}
                    </select>
                </div>
              </article>
            ))}
          </div>
        )}

        {showSummary && (
          <div ref={summaryRef} data-stay-summary className="sticky bottom-5 z-30 mt-10 flex flex-col items-center justify-between gap-4 rounded-[1.75rem] bg-[#0F2A43] px-6 py-5 text-white shadow-2xl md:flex-row">
            <div>
              <p className="text-sm font-semibold">
                {localize(`Đã chọn ${selectedRoomTotal} phòng thuộc ${selectedRoomBreakdown.length} loại`, `${selectedRoomTotal} rooms selected across ${selectedRoomBreakdown.length} types`)}
              </p>
              <ul className="mt-2 flex flex-wrap gap-2" aria-label={localize("Chi tiết phòng đã chọn", "Selected room details")}>
                {selectedRoomBreakdown.map(({ room, quantity }) => {
                  const name = localize(room.typeName, room.typeNameEn);
                  const viLabel = /^phòng\s/i.test(name) ? `${quantity} ${name}` : `${quantity} Phòng ${name}`;
                  const enLabel = `${quantity} ${name}${quantity === 1 ? " room" : " rooms"}`;
                  return <li key={room.id} className="rounded-full border border-white/18 bg-white/10 px-3 py-1 text-xs font-bold text-[#FFFDF8]">{localize(viLabel, enLabel)}</li>;
                })}
              </ul>
              <p className={`mt-2 text-xs font-semibold ${hasEnoughGuestCapacity ? "text-emerald-200" : "text-amber-200"}`}>
                {localize(
                  `Sức chứa ${selectedGuestCapacity} khách · Đơn khai báo ${totalGuests} khách${hasEnoughGuestCapacity ? "" : ` · Còn thiếu ${totalGuests - selectedGuestCapacity}`}`,
                  `Capacity ${selectedGuestCapacity} · ${totalGuests} declared guests${hasEnoughGuestCapacity ? "" : ` · ${totalGuests - selectedGuestCapacity} short`}`,
                )}
              </p>
            </div>
            <div className="flex w-full flex-col items-stretch gap-3 sm:w-auto sm:flex-row sm:items-center">
              <div className="rounded-xl border border-white/15 bg-white/8 px-4 py-2.5 text-left sm:min-w-52 sm:text-right">
                <p className="text-[9px] font-bold uppercase tracking-[0.14em] text-[#D9C38F]">
                  {hasCompleteSelectedEstimate
                    ? localize("Tạm tính tiền phòng", "Estimated room charge")
                    : localize("Giá tham khảo", "Reference price")}
                </p>
                <p className="mt-0.5 text-lg font-extrabold tabular-nums text-white">{formatVND(selectedEstimatedRoomTotal)}</p>
                <p className="mt-0.5 text-[10px] font-medium text-white/65">
                  {localize("Chưa gồm khách thêm và dịch vụ", "Extra guests and services not included")}
                </p>
              </div>
              <button
                onClick={continueBooking}
                disabled={!hasEnoughGuestCapacity}
                className="min-h-12 rounded-[1.25rem] bg-[#B8944F] px-7 py-4 text-xs font-bold uppercase tracking-[0.18em] text-[var(--hotel-navy)] transition hover:bg-[#C9A863] disabled:cursor-not-allowed disabled:bg-white/20 disabled:text-white/55"
              >
                {localize("Tiếp tục đặt phòng", "Continue booking")}
              </button>
            </div>
          </div>
        )}
      </section>

      <ReservationRoomQuickViewModal
        room={previewRoom}
        selectedQuantity={previewRoom ? selectedRooms[previewRoom.id] || 0 : 0}
        onQuantityChange={(quantity) => {
          if (previewRoom) updateQuantity(previewRoom, quantity);
        }}
        onClose={() => setPreviewRoomId(null)}
      />
      {toast && <Toast message={toast.message} type={toast.type} onClose={() => setToast(null)} />}
    </div>
  );
}
