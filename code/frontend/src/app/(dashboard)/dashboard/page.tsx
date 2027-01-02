"use client";

import React, { useEffect, useMemo, useRef, useState } from "react";
import Link from "next/link";
import { verifyProfile } from "@/lib/api";
import { toDateInputValue } from "@/lib/business-statistics";
import { useLanguage } from "@/components/i18n/LanguageProvider";

import {
  initialDashboard, readDashboard,
  type AttentionItem, type AttentionType, type DashboardData, type DashboardRole,
} from "./dashboard-data";

const normalizeRole = (profile?: { type?: string; role?: string }): DashboardRole | null => {
  const value = String(profile?.type || profile?.role || "")
    .replace("ROLE_", "")
    .toUpperCase();
  return value === "ADMIN" || value === "STAFF" ? value : null;
};

export default function DashboardOverview() {
  const { localeTag, localize } = useLanguage();
  const [panels, setPanels] = useState<DashboardData>(initialDashboard);
  const [role, setRole] = useState<DashboardRole | null>(null);
  const [profileError, setProfileError] = useState(false);
  const [phase, setPhase] = useState<"initial" | "refresh" | "idle">("initial");
  const activeRead = useRef<symbol | null>(null);
  const [userName, setUserName] = useState("Nhân viên");

  const loadDashboard = async (refresh: boolean, knownRole: DashboardRole | null) => {
    // cachedGet shares pending reads even with force. Never start a second batch
    // until all reads from the previous one have settled, including role data.
    if (activeRead.current !== null) return;
    const batch = Symbol();
    activeRead.current = batch;
    const current = () => activeRead.current === batch;
    setPhase(refresh ? "refresh" : "initial");
    setProfileError(false);
    try {
      let effectiveRole = knownRole;
      if (!effectiveRole) {
        const profile = await verifyProfile<{ type?: string; role?: string; username: string; fullName?: string }>();
        if (!current()) return;
        effectiveRole = normalizeRole(profile);
        if (!effectiveRole) throw new Error("Dashboard access unavailable");
        setRole(effectiveRole);
        const name = profile.fullName || profile.username;
        if (name) setUserName(name.split(" ").filter(Boolean).slice(-1)[0]);
      }
      const result = await readDashboard(effectiveRole, toDateInputValue(new Date()), refresh, partial => {
        if (current()) setPanels(previous => ({ ...previous, ...partial }));
      });
      if (current() && refresh) setPanels(result);
    } catch {
      if (current()) setProfileError(true);
    } finally {
      if (current()) {
        activeRead.current = null;
        setPhase("idle");
      }
    }
  };

  useEffect(() => {
    void loadDashboard(false, null);
    return () => { activeRead.current = null; };
  }, []);

  const isRefreshing = phase === "refresh";
  const summary = panels.summary.status === "ready" ? panels.summary.data : null;
  const attentionItems = panels.attention.status === "ready" ? panels.attention.data : null;
  const workspace = panels.workspace.status === "ready" ? panels.workspace.data : null;
  const moneySnapshot = workspace?.role === "ADMIN" ? workspace.money : null;
  const cashierShift = workspace?.role === "STAFF" ? workspace.shift : undefined;
  const error = profileError
    ? localize("Không thể tải dữ liệu Tổng quan. Vui lòng thử làm mới.", "The overview could not be loaded. Please refresh and try again.")
    : Object.values(panels).some(panel => panel.status === "error")
      ? localize("Một phần dữ liệu chưa tải được. Vui lòng thử làm mới.", "Some data could not be loaded. Please refresh to try again.")
      : "";
  const shiftHeading = panels.workspace.status === "loading"
    ? localize("Đang tải thông tin ca...", "Loading shift...")
    : cashierShift === undefined
      ? localize("Chưa có thông tin ca", "Shift information unavailable")
      : cashierShift?.workShiftSessionId
        ? localize("Đã check-in ca", "Checked in")
        : cashierShift
          ? localize("Ca thu ngân chưa liên kết", "Cashier shift not linked")
          : localize("Chưa có ca thu ngân đang mở", "No open cashier shift");

  const attentionCopy = (item: AttentionItem) => {
    const copy: Record<AttentionType, { title: string; detail: string }> = {
      CANCELLATION_REQUEST: {
        title: localize("Yêu cầu hủy chờ duyệt", "Cancellation awaiting review"),
        detail: localize("Xác nhận hoặc từ chối yêu cầu hủy", "Approve or reject the cancellation"),
      },
      REFUND_OVERDUE: {
        title: localize("Hoàn tiền đã quá hạn", "Refund is overdue"),
        detail: localize("Ưu tiên đối chiếu và hoàn tất", "Prioritize reconciliation and completion"),
      },
      NO_SHOW_CANDIDATE: {
        title: localize("Cần xác minh no-show", "Potential no-show"),
        detail: localize("Liên hệ khách trước khi xử lý", "Contact the guest before processing"),
      },
      CHECK_OUT_OVERDUE: {
        title: localize("Khách quá giờ trả phòng", "Checkout is overdue"),
        detail: localize("Đối soát, liên hệ khách và xử lý phụ phí", "Reconcile, contact the guest and apply fees"),
      },
      DRAFT_OVERDUE: {
        title: localize("Đơn cọc lâu chưa xác nhận", "Deposit booking awaiting confirmation"),
        detail: localize("Kiểm tra tiền cọc và xác nhận đơn", "Verify the deposit and confirm the booking"),
      },
      DRAFT_PENDING: {
        title: localize("Đơn chờ xác nhận", "Reservation awaiting confirmation"),
        detail: localize("Kiểm tra tiền cọc trong thời gian quy định", "Verify the deposit within the allowed time"),
      },
      CHECK_IN_LATE: {
        title: localize("Khách check-in trễ", "Guest is late for check-in"),
        detail: localize("Liên hệ khách trong ngày", "Contact the guest today"),
      },
      REFUND_PENDING: {
        title: localize("Hoàn tiền chờ xử lý", "Refund awaiting processing"),
        detail: localize("Hoàn tất trước khi quá hạn", "Complete it before it becomes overdue"),
      },
      ARRIVING_SOON: {
        title: localize("Khách sắp đến", "Guest arriving soon"),
        detail: localize("Kiểm tra phòng và thông tin nhận phòng", "Check room readiness and arrival details"),
      },
    };
    return copy[item.type] || { title: item.title, detail: item.detail };
  };

  const formatDateTime = (value?: string) => {
    if (!value) return localize("Chưa có", "Not available");
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    return date.toLocaleString(localeTag, {
      day: "2-digit",
      month: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
    });
  };

  const formatMoney = (value?: number) => value == null || !Number.isFinite(value) ? "—" : value.toLocaleString(localeTag, {
    style: "currency",
    currency: "VND",
    maximumFractionDigits: 0,
  });

  const severityStyle = {
    DANGER: {
      label: localize("Khẩn cấp", "Urgent"),
      badge: "border-rose-200 bg-rose-50 text-rose-700",
      dot: "bg-rose-600",
    },
    WARNING: {
      label: localize("Cần xử lý", "Action needed"),
      badge: "border-amber-200 bg-amber-50 text-amber-800",
      dot: "bg-amber-500",
    },
    INFO: {
      label: localize("Theo dõi", "Monitor"),
      badge: "border-blue-200 bg-blue-50 text-blue-700",
      dot: "bg-blue-600",
    },
  } as const;

  const queueCounts = useMemo(() => attentionItems && ({
    urgent: attentionItems.filter((item) => item.severity === "DANGER").length,
    warning: attentionItems.filter((item) => item.severity === "WARNING").length,
    monitoring: attentionItems.filter((item) => item.severity === "INFO").length,
  }), [attentionItems]);

  const primaryMetrics = !summary ? [] : [
    {
      label: localize("Khách đến hôm nay", "Arrivals today"),
      value: summary.arrivalsToday,
      detail: localize(`${summary.pendingConfirmations ?? "—"} đơn chờ xác nhận`, `${summary.pendingConfirmations ?? "—"} awaiting confirmation`),
      href: "/dashboard/reservations",
      accent: "border-t-blue-500",
    },
    {
      label: localize("Đang lưu trú", "Active stays"),
      value: summary.activeStays,
      detail: localize(`${summary.occupiedRooms ?? "—"} phòng đang có khách`, `${summary.occupiedRooms ?? "—"} occupied rooms`),
      href: "/dashboard/guest",
      accent: "border-t-emerald-500",
    },
    {
      label: localize("Trả phòng hôm nay", "Departures today"),
      value: summary.departuresToday,
      detail: localize("Kiểm tra tiền và dịch vụ trước khi trả", "Check settlement and services before checkout"),
      href: "/dashboard/reservations",
      accent: "border-t-[#B8944F]",
    },
    {
      label: localize("Phòng cần xử lý", "Rooms needing action"),
      value: summary.dirtyRooms == null || summary.cleaningRooms == null || summary.maintenanceRooms == null
        ? "—" : summary.dirtyRooms + summary.cleaningRooms + summary.maintenanceRooms,
      detail: localize(`${summary.dirtyRooms ?? "—"} cần dọn · ${summary.cleaningRooms ?? "—"} đang dọn · ${summary.maintenanceRooms ?? "—"} bảo trì`, `${summary.dirtyRooms ?? "—"} dirty · ${summary.cleaningRooms ?? "—"} cleaning · ${summary.maintenanceRooms ?? "—"} maintenance`),
      href: "/dashboard/rooms",
      accent: "border-t-rose-500",
    },
  ];

  const operationalQueues = [
    {
      label: localize("Đơn chờ xác nhận", "Awaiting confirmation"),
      value: summary?.pendingConfirmations,
      href: "/dashboard/reservations",
      tone: "bg-amber-50 text-amber-900 border-amber-200",
    },
    {
      label: localize("Yêu cầu hủy", "Cancellation requests"),
      value: summary?.cancellationRequests,
      href: "/dashboard/reservations",
      tone: "bg-rose-50 text-rose-900 border-rose-200",
    },
    {
      label: localize("Dịch vụ chờ phục vụ", "Services awaiting fulfilment"),
      value: summary?.pendingServiceRequests,
      href: "/dashboard/reservations?serviceQueue=1",
      tone: "bg-blue-50 text-blue-900 border-blue-200",
    },
    {
      label: localize("Liên hệ chưa hoàn tất", "Open contact requests"),
      value: summary?.openContactMessages,
      href: "/dashboard/contact-messages",
      tone: "bg-violet-50 text-violet-900 border-violet-200",
    },
  ];

  const roomHealth = !summary ? [] : [
    { label: localize("Sẵn sàng", "Ready"), value: summary.availableRooms, dot: "bg-emerald-500" },
    { label: localize("Đang có khách", "Occupied"), value: summary.occupiedRooms, dot: "bg-blue-500" },
    { label: localize("Cần dọn", "Needs cleaning"), value: summary.dirtyRooms, dot: "bg-amber-500" },
    { label: localize("Đang dọn", "Cleaning"), value: summary.cleaningRooms, dot: "bg-violet-500" },
    { label: localize("Bảo trì", "Maintenance"), value: summary.maintenanceRooms, dot: "bg-rose-500" },
    { label: localize("Ngừng kinh doanh", "Sales suspended"), value: summary.suspendedRooms, dot: "bg-slate-500" },
  ];

  const quickLinks = [
    ["/dashboard/reservations", localize("Đặt phòng", "Reservations"), localize("Xác nhận, check-in và checkout", "Confirm, check in and check out")],
    ["/dashboard/rooms", localize("Sơ đồ phòng", "Room board"), localize("Xem phòng trống và tình trạng dọn", "View availability and cleaning")],
    ["/dashboard/guest", localize("Khách lưu trú", "In-house guests"), localize("Tra cứu khách theo từng đơn", "Find guests by reservation")],
    ["/dashboard/services", localize("Dịch vụ thêm", "Add-on services"), localize("Xác nhận và hoàn tất phục vụ", "Confirm and fulfil service orders")],
    ["/dashboard/contact-messages", localize("Liên hệ", "Contact requests"), localize("Theo dõi yêu cầu hỗ trợ", "Track support requests")],
    role === "ADMIN"
      ? ["/dashboard/statistics", localize("Báo cáo thu chi", "Money report"), localize("Thu, hoàn và thu ròng", "Payments, refunds and net receipts")]
      : ["/dashboard/work-schedules", localize("Ca làm việc", "Work shift"), localize("Check-in, điểm danh và bàn giao cuối ca", "Check in, attendance and end-of-shift handover")],
  ];

  const occupancyAngle = summary?.occupancyRate == null
    ? null : Math.max(0, Math.min(100, summary.occupancyRate)) * 3.6;

  return (
    <div className="ops-page mx-auto w-full max-w-[1600px] space-y-5 p-4 sm:p-6 lg:p-8">
      <header className="ops-section-header overflow-hidden rounded-2xl border px-5 py-6 sm:px-7">
        <div className="flex flex-col gap-5 lg:flex-row lg:items-end lg:justify-between">
          <div className="max-w-3xl">
            <p className="text-xs font-bold uppercase tracking-[0.2em] text-[#E4C780]">
              {localize("Trung tâm điều hành", "Operations command center")}
            </p>
            <h1 className="mt-2 text-3xl font-bold tracking-tight text-white sm:text-4xl">
              {localize(`Chào ${userName}, hôm nay cần làm gì?`, `Hello ${userName}, what needs attention today?`)}
            </h1>
            <p className="mt-2 max-w-2xl text-sm leading-6 text-white/68">
              {localize(
                "Ưu tiên công việc đang chờ, theo dõi khách đến–đi và mở đúng màn hình nghiệp vụ để xử lý.",
                "Prioritize pending work, monitor arrivals and departures, and open the right operational workspace.",
              )}
            </p>
          </div>
          <div className="flex flex-wrap items-center gap-3">
            <div className="rounded-lg border border-white/15 bg-white/5 px-4 py-2.5 text-xs text-white/65">
              <span className="block font-bold uppercase tracking-[0.14em] text-white/45">{localize("Cập nhật", "Updated")}</span>
              <span className="mt-1 block font-semibold tabular-nums text-white">{formatDateTime(summary?.generatedAt)}</span>
            </div>
            <button
              type="button"
              disabled={phase !== "idle"}
              aria-busy={phase !== "idle" || undefined}
              onClick={() => void loadDashboard(true, role)}
              className="inline-flex min-h-11 items-center justify-center gap-2 rounded-lg border border-white/20 bg-white/8 px-4 text-sm font-bold text-white transition hover:bg-white/15 focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#E4C780] disabled:cursor-wait disabled:opacity-70"
            >
              {isRefreshing && <span aria-hidden="true" className="h-4 w-4 animate-spin rounded-full border-2 border-current border-r-transparent" />}
              {isRefreshing ? localize("Đang làm mới...", "Refreshing...") : localize("Làm mới", "Refresh")}
            </button>
            <Link href="/dashboard/reservations" className="inline-flex min-h-11 items-center rounded-lg bg-[#B8944F] px-5 text-sm font-bold text-[#0F2A43] transition hover:bg-[#C8A65F] focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-white">
              {localize("Mở đặt phòng", "Open reservations")}
            </Link>
          </div>
        </div>
      </header>

      {error && <div className="rounded-xl border border-amber-200 bg-amber-50 px-4 py-3 text-sm font-semibold text-amber-900" role="alert">{error}</div>}

      <section aria-labelledby="today-operations-title">
        <div className="mb-3 flex items-end justify-between gap-4">
          <div>
            <h2 id="today-operations-title" className="text-xl font-bold text-[#0F2A43]">{localize("Tình hình hôm nay", "Today at a glance")}</h2>
            <p className="mt-1 text-sm text-[#66727C]">{localize("Số liệu vận hành thực tế, không thay thế trang nghiệp vụ chi tiết.", "Live operational figures; detailed work remains in each workspace.")}</p>
          </div>
          <span className="hidden text-xs font-bold uppercase tracking-[0.14em] text-[#80632F] sm:block">{role === "ADMIN" ? localize("Quản lý", "Manager") : role === "STAFF" ? localize("Lễ tân", "Reception") : ""}</span>
        </div>
        {panels.summary.status === "loading" && !profileError ? (
          <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4">{[0, 1, 2, 3].map((item) => <div key={item} className="ops-panel-strong h-32 animate-pulse rounded-xl" />)}</div>
        ) : !summary ? (
          <p className="ops-panel-strong rounded-xl p-4 text-sm font-semibold text-amber-900">{localize("Chưa tải được số liệu vận hành.", "Operational figures are unavailable.")}</p>
        ) : (
          <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4">
            {primaryMetrics.map((metric) => (
              <Link key={metric.label} href={metric.href} className={`ops-panel-strong group rounded-xl border border-t-4 ${metric.accent} p-5 transition hover:-translate-y-0.5 hover:border-[#B8944F]/55 hover:shadow-lg`}>
                <div className="flex items-start justify-between gap-3">
                  <p className="text-sm font-semibold text-[#66727C]">{metric.label}</p>
                  <span aria-hidden="true" className="text-[#80632F] transition group-hover:translate-x-0.5">→</span>
                </div>
                <p className="mt-2 text-3xl font-bold tabular-nums text-[#0F2A43]">{metric.value ?? "—"}</p>
                <p className="mt-3 border-t border-[#0F2A43]/8 pt-3 text-xs font-medium leading-5 text-[#66727C]">{metric.detail}</p>
              </Link>
            ))}
          </div>
        )}
      </section>

      <div className="grid gap-5 xl:grid-cols-[1.45fr_0.75fr]">
        <section className="ops-panel-strong overflow-hidden rounded-xl border" aria-labelledby="attention-title">
          <div className="flex flex-col gap-4 border-b border-[#0F2A43]/10 px-5 py-5 sm:flex-row sm:items-center sm:justify-between">
            <div>
              <div className="flex items-center gap-3">
                <h2 id="attention-title" className="text-xl font-bold text-[#0F2A43]">{localize("Việc cần xử lý", "Work requiring attention")}</h2>
                {attentionItems && <span className="rounded-md bg-[#0F2A43] px-2.5 py-1 text-xs font-bold tabular-nums text-white">{attentionItems.length}</span>}
              </div>
              <p className="mt-1 text-sm text-[#66727C]">{localize("Ưu tiên theo mức độ rủi ro và hạn gần nhất.", "Prioritized by risk and nearest deadline.")}</p>
            </div>
            {queueCounts && (
              <div className="flex flex-wrap gap-2 text-xs font-bold">
                <span className="rounded-md border border-rose-200 bg-rose-50 px-2.5 py-1.5 text-rose-700">{queueCounts.urgent} {localize("khẩn cấp", "urgent")}</span>
                <span className="rounded-md border border-amber-200 bg-amber-50 px-2.5 py-1.5 text-amber-800">{queueCounts.warning} {localize("cần xử lý", "action")}</span>
                <span className="rounded-md border border-blue-200 bg-blue-50 px-2.5 py-1.5 text-blue-700">{queueCounts.monitoring} {localize("theo dõi", "monitor")}</span>
              </div>
            )}
          </div>

          <div className="grid gap-2 border-b border-[#0F2A43]/10 bg-[#F5F2EA] p-3 sm:grid-cols-2 lg:grid-cols-4">
            {operationalQueues.map((item) => (
              <Link key={item.label} href={item.href} className={`rounded-lg border p-3 transition hover:-translate-y-0.5 hover:bg-white ${item.tone}`}>
                <div className="flex items-center justify-between gap-2"><span className="text-xs font-bold leading-4">{item.label}</span><span className="text-xl font-bold tabular-nums">{item.value ?? "—"}</span></div>
              </Link>
            ))}
          </div>

          {panels.attention.status === "loading" && !profileError ? (
            <div className="space-y-2 p-4">{[0, 1, 2, 3].map((item) => <div key={item} className="h-20 animate-pulse rounded-lg bg-[var(--ops-surface-muted)]" />)}</div>
          ) : !attentionItems ? (
            <p className="px-5 py-8 text-sm font-semibold text-amber-900">
              {localize("Chưa tải được danh sách việc cần xử lý.", "The work queue is unavailable.")}
            </p>
          ) : attentionItems.length ? (
            <div className="divide-y divide-[#0F2A43]/8">
              {attentionItems.slice(0, 6).map((item, index) => {
                const copy = attentionCopy(item);
                const style = severityStyle[item.severity];
                return (
                  <Link key={`${item.type}-${item.reservationId}-${index}`} href={`/dashboard/reservations?reservationId=${item.reservationId}`} className="group grid gap-3 px-5 py-4 transition hover:bg-[#F8F5EE] sm:grid-cols-[auto_1fr_auto] sm:items-center">
                    <span aria-hidden="true" className={`h-2.5 w-2.5 rounded-full ${style.dot}`} />
                    <div className="min-w-0">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className={`rounded-md border px-2 py-0.5 text-[10px] font-bold ${style.badge}`}>{style.label}</span>
                        <span className="text-xs font-bold text-[#0F2A43]">{item.reservationCode}</span>
                        <span className="truncate text-xs text-[#66727C]">{item.customerName || localize("Khách hàng", "Guest")}</span>
                      </div>
                      <p className="mt-1 text-sm font-bold text-[#0F2A43]">{copy.title}</p>
                      <p className="mt-0.5 text-xs leading-5 text-[#66727C]">{copy.detail}</p>
                    </div>
                    <div className="flex items-center justify-between gap-3 text-right sm:block">
                      <p className="text-[10px] font-bold uppercase tracking-[0.12em] text-[#88929B]">{localize("Hạn", "Due")}</p>
                      <p className="mt-1 text-xs font-semibold tabular-nums text-[#0F2A43]">{formatDateTime(item.dueAt)}</p>
                      {Number(item.amount || 0) > 0 && <p className="mt-1 text-xs font-bold tabular-nums text-rose-700">{formatMoney(item.amount)}</p>}
                    </div>
                  </Link>
                );
              })}
            </div>
          ) : (
            <div className="px-5 py-10 text-center">
              <div className="mx-auto flex h-11 w-11 items-center justify-center rounded-full bg-emerald-50 text-lg font-bold text-emerald-700">✓</div>
              <h3 className="mt-3 text-base font-bold text-[#0F2A43]">{localize("Không có việc tồn đọng", "No outstanding work")}</h3>
              <p className="mt-1 text-sm text-[#66727C]">{localize("Không có cảnh báo nào trong danh sách này.", "There are no alerts in this list.")}</p>
            </div>
          )}
          {attentionItems && attentionItems.length > 6 && <div className="border-t border-[#0F2A43]/10 px-5 py-3 text-right"><Link href="/dashboard/reservations" className="text-sm font-bold text-[#0F2A43] hover:text-[#80632F]">{localize(`Xem thêm ${attentionItems.length - 6} việc`, `View ${attentionItems.length - 6} more`)}</Link></div>}
        </section>

        <div className="space-y-5">
          <section className="ops-panel-strong rounded-xl border p-5" aria-labelledby="room-status-title">
            <div className="flex items-start justify-between gap-3">
              <div>
                <h2 id="room-status-title" className="text-lg font-bold text-[#0F2A43]">{localize("Tình trạng phòng", "Room readiness")}</h2>
                {summary && (
                  <p className="mt-1 text-xs text-[#66727C]">
                    {summary.totalRooms} {localize("phòng vật lý", "physical rooms")}
                    {summary.sellableRooms != null && localize(` · ${summary.sellableRooms} phòng kinh doanh`, ` · ${summary.sellableRooms} in inventory`)}
                  </p>
                )}
              </div>
              <Link href="/dashboard/rooms" className="text-xs font-bold text-[#80632F] hover:text-[#0F2A43]">{localize("Mở sơ đồ", "Open board")} →</Link>
            </div>
            {!summary ? (
              <p className="mt-4 text-sm font-semibold text-[#66727C]">
                {panels.summary.status === "loading" && !profileError
                  ? localize("Đang tải tình trạng phòng...", "Loading room readiness...")
                  : localize("Chưa tải được tình trạng phòng.", "Room readiness is unavailable.")}
              </p>
            ) : (
              <div className="mt-5 flex flex-wrap items-center gap-5">
                {occupancyAngle != null && (
                  <div className="relative h-28 w-28 shrink-0 rounded-full" style={{ background: `conic-gradient(#B8944F ${occupancyAngle}deg, rgba(15,42,67,0.09) 0deg)` }}>
                    <div className="absolute inset-3 flex flex-col items-center justify-center rounded-full bg-[#FBFAF6]"><span className="text-2xl font-bold tabular-nums text-[#0F2A43]">{summary.occupancyRate}%</span><span className="text-[10px] font-bold uppercase text-[#66727C]">{localize("công suất", "occupied")}</span></div>
                  </div>
                )}
                <div className="grid min-w-0 flex-[1_1_190px] grid-cols-2 gap-x-4 gap-y-3">
                  {roomHealth.map((item) => <div key={item.label}><div className="flex items-center gap-2"><span className={`h-2 w-2 rounded-full ${item.dot}`} /><span className="text-[11px] font-semibold text-[#66727C]">{item.label}</span></div><p className="mt-1 pl-4 text-lg font-bold tabular-nums text-[#0F2A43]">{item.value ?? "—"}</p></div>)}
                </div>
              </div>
            )}
            <p className="mt-4 border-t border-[#0F2A43]/8 pt-3 text-[11px] leading-5 text-[#66727C]">{localize("Phòng kinh doanh gồm cả phòng đang có khách. Chỉ phòng trống và sạch mới sẵn sàng giao cho khách.", "Inventory includes occupied rooms. Only vacant, clean rooms are ready for handover.")}</p>
          </section>

          {role === "ADMIN" ? (
            <section className="overflow-hidden rounded-xl border border-[#0F2A43]/15 bg-[#0F2A43] p-5 text-white" aria-labelledby="money-today-title">
              <div className="flex items-start justify-between gap-3"><div><p className="text-[10px] font-bold uppercase tracking-[0.16em] text-[#E4C780]">{localize("Quản lý", "Manager")}{moneySnapshot && ` · ${moneySnapshot.day}`}</p><h2 id="money-today-title" className="mt-1 text-lg font-bold">{localize("Thu chi nhanh", "Money snapshot")}</h2></div><Link href="/dashboard/statistics" className="text-xs font-bold text-[#E4C780] hover:text-white">{localize("Xem báo cáo", "Open report")} →</Link></div>
              {panels.workspace.status !== "ready" && (
                <p className="mt-3 text-sm text-white/85">
                  {panels.workspace.status === "loading"
                    ? localize("Đang tải thu chi...", "Loading money snapshot...")
                    : localize("Chưa tải được thu chi.", "Money snapshot is unavailable.")}
                </p>
              )}
              <div className="mt-4 grid grid-cols-1 gap-2 sm:grid-cols-3">
                <div className="rounded-lg bg-white/7 p-3"><p className="text-[10px] font-bold uppercase text-white/55">{localize("Tổng thu", "Income")}</p><p className="mt-1 break-words text-base font-bold tabular-nums">{moneySnapshot ? formatMoney(moneySnapshot.totalIncome) : "—"}</p></div>
                <div className="rounded-lg bg-white/7 p-3"><p className="text-[10px] font-bold uppercase text-white/55">{localize("Hoàn", "Refund")}</p><p className="mt-1 break-words text-base font-bold tabular-nums text-rose-200">{moneySnapshot ? formatMoney(moneySnapshot.totalRefund) : "—"}</p></div>
                <div className="rounded-lg bg-[#B8944F]/20 p-3"><p className="text-[10px] font-bold uppercase text-[#E4C780]">{localize("Thu ròng", "Net receipts")}</p><p className="mt-1 break-words text-base font-bold tabular-nums text-[#F8E7B4]">{moneySnapshot ? formatMoney(moneySnapshot.netRevenue) : "—"}</p></div>
              </div>
              <p className="mt-3 text-[11px] leading-5 text-white/55">{localize("Chỉ tính các khoản thu và hoàn đã hoàn tất. Giao dịch ngân hàng chưa ghép đơn được loại trừ.", "Only completed payments and refunds count. Unmatched bank transactions are excluded.")}</p>
            </section>
          ) : role === "STAFF" ? (
            <section className="ops-panel-strong rounded-xl border p-5" aria-labelledby="cashier-shift-title">
              <div className="flex items-start justify-between gap-3"><div><p className="text-[10px] font-bold uppercase tracking-[0.16em] text-[#80632F]">{localize("Lễ tân · Ca làm việc", "Reception · Work shift")}</p><h2 id="cashier-shift-title" className="mt-1 text-lg font-bold text-[#0F2A43]">{shiftHeading}</h2></div><Link href="/dashboard/work-schedules" className="text-xs font-bold text-[#80632F] hover:text-[#0F2A43]">{localize("Mở ca làm việc", "Open work shift")} →</Link></div>
              {cashierShift ? <><p className="mt-3 text-xs font-bold text-[#66727C]">{cashierShift.shiftCode} · {cashierShift.movementCount ?? "—"} {localize("biến động tiền mặt", "cash movements")}</p>
                <p className="mt-1 text-xs leading-5 text-[#52616E]">{localize(
                  "Tiền mặt theo ca, chuyển khoản theo khung giờ. Không cộng các ca trùng giờ.",
                  "Cash belongs to this shift. Transfers cover the time window. Do not add overlapping shifts.",
                )}</p><div className="mt-4 grid grid-cols-1 gap-2 sm:grid-cols-3"><div className="rounded-lg bg-emerald-50 p-3"><p className="text-[10px] font-bold uppercase text-emerald-700">{localize("Thu", "Income")}</p><p className="mt-1 break-words text-sm font-bold tabular-nums text-emerald-900">{formatMoney(cashierShift.totalIncomeAmount)}</p></div><div className="rounded-lg bg-rose-50 p-3"><p className="text-[10px] font-bold uppercase text-rose-700">{localize("Hoàn", "Refund")}</p><p className="mt-1 break-words text-sm font-bold tabular-nums text-rose-900">{formatMoney(cashierShift.totalRefundAmount)}</p></div><div className="rounded-lg bg-[#0F2A43]/6 p-3"><p className="text-[10px] font-bold uppercase text-[#66727C]">{localize("Thu ròng", "Net receipts")}</p><p className="mt-1 break-words text-sm font-bold tabular-nums text-[#0F2A43]">{formatMoney(cashierShift.netAmount)}</p></div></div></> : panels.workspace.status !== "loading" && (
                <p className="mt-3 text-sm leading-6 text-[#66727C]">{cashierShift === undefined
                  ? localize("Hãy làm mới để kiểm tra trạng thái ca.", "Refresh to check shift status.")
                  : localize("Vào ca để điểm danh và tự động mở ca thu ngân. Quản lý không cần thao tác này.", "Check in to start attendance and automatically open the cashier shift. Managers can skip this step.")}</p>
              )}
            </section>
          ) : null}
        </div>
      </div>

      <section className="ops-panel-strong rounded-xl border p-5" aria-labelledby="quick-workspaces-title">
        <div className="flex flex-col gap-2 border-b border-[#0F2A43]/10 pb-4 sm:flex-row sm:items-end sm:justify-between"><div><h2 id="quick-workspaces-title" className="text-lg font-bold text-[#0F2A43]">{localize("Mở nhanh khu vực làm việc", "Quick workspaces")}</h2><p className="mt-1 text-xs text-[#66727C]">{localize("Tổng quan chỉ để định hướng; dữ liệu được xử lý tại trang nghiệp vụ tương ứng.", "The overview guides work; changes happen in the corresponding workspace.")}</p></div>{summary?.bookingsCreatedToday != null && <p className="text-xs font-semibold text-[#66727C]">{localize(`${summary.bookingsCreatedToday} đơn tạo hôm nay`, `${summary.bookingsCreatedToday} bookings created today`)}</p>}</div>
        <div className="mt-4 grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
          {quickLinks.map(([href, label, detail]) => <Link key={href} href={href} className="ops-panel group rounded-lg border p-4 transition hover:-translate-y-0.5 hover:border-[#B8944F]/60 hover:bg-white"><div className="flex items-start justify-between gap-3"><div><h3 className="text-sm font-bold text-[#0F2A43]">{label}</h3><p className="mt-1 text-xs leading-5 text-[#66727C]">{detail}</p></div><span aria-hidden="true" className="text-[#80632F] transition group-hover:translate-x-0.5">→</span></div></Link>)}
        </div>
      </section>
    </div>
  );
}
