import { cachedGet } from "@/lib/api";

export type AttentionType =
  | "CANCELLATION_REQUEST"
  | "REFUND_OVERDUE"
  | "NO_SHOW_CANDIDATE"
  | "CHECK_OUT_OVERDUE"
  | "DRAFT_PENDING"
  | "DRAFT_OVERDUE"
  | "CHECK_IN_LATE"
  | "REFUND_PENDING"
  | "ARRIVING_SOON";

export type AttentionItem = {
  type: AttentionType;
  severity: "INFO" | "WARNING" | "DANGER";
  reservationId: number;
  reservationCode: string;
  customerName: string;
  title: string;
  detail: string;
  dueAt?: string;
  amount?: number;
};

type DashboardSummary = {
  generatedAt?: string;
  arrivalsToday: number;
  departuresToday: number;
  activeStays: number;
  bookingsCreatedToday: number;
  pendingConfirmations: number;
  cancellationRequests: number;
  pendingServiceRequests: number;
  openContactMessages: number;
  totalRooms: number;
  suspendedRooms: number;
  sellableRooms: number;
  availableRooms: number;
  occupiedRooms: number;
  maintenanceRooms: number;
  dirtyRooms: number;
  cleaningRooms: number;
  occupancyRate: number;
  customerAccounts: number;
  customerProfiles: number;
};

type MoneySnapshot = {
  day: string;
  cashIncome: number;
  transferIncome: number;
  totalIncome: number;
  cashRefund: number;
  transferRefund: number;
  totalRefund: number;
  netRevenue: number;
  paymentCount: number;
  refundCount: number;
};

type CashierShiftSnapshot = {
  id: number;
  workShiftSessionId?: number | null;
  shiftCode: string;
  status: string;
  openedAtUtc?: string;
  movementCount: number;
  cashIncomeAmount: number;
  transferIncomeAmount: number;
  totalIncomeAmount: number;
  cashRefundAmount: number;
  transferRefundAmount: number;
  totalRefundAmount: number;
  netAmount: number;
};

export type DashboardRole = "ADMIN" | "STAFF";

type Panel<T> =
  | { status: "loading" }
  | { status: "error" }
  | { status: "ready"; data: T };

type RoleData = { role: "ADMIN"; money: MoneySnapshot } | { role: "STAFF"; shift: CashierShiftSnapshot | null };

export type DashboardData = {
  summary: Panel<DashboardSummary>;
  attention: Panel<AttentionItem[]>;
  workspace: Panel<RoleData>;
};

export const initialDashboard: DashboardData = {
  summary: { status: "loading" },
  attention: { status: "loading" },
  workspace: { status: "loading" },
};

type Payload<T> = { success?: boolean; data?: T | null };

async function readPanel<T, U>(
  url: string,
  ttlMs: number,
  refresh: boolean,
  parse: (data: T | null | undefined) => U,
): Promise<Panel<U>> {
  try {
    const { data: payload } = await cachedGet<Payload<T>>(url, {
      ttlMs, force: refresh, config: { timeout: 20_000 },
    });
    // A successful "no current shift" response may omit the data field.
    if (!payload || typeof payload !== "object" || payload.success === false
      || (!("data" in payload) && payload.success !== true)) {
      return { status: "error" };
    }
    return { status: "ready", data: parse(payload.data) };
  } catch {
    return { status: "error" };
  }
}

function parseSummary(data: DashboardSummary | null | undefined) {
  if (!data || !Number.isFinite(data.totalRooms) || !Number.isFinite(data.arrivalsToday)
    || (data.generatedAt != null && typeof data.generatedAt !== "string")) {
    throw new Error("Invalid operations summary");
  }
  return data;
}

function parseAttention(data: { items: AttentionItem[]; total?: number } | null | undefined) {
  if (!Array.isArray(data?.items) || (data.total != null && data.total !== data.items.length)
    || data.items.some(item => !item || !["INFO", "WARNING", "DANGER"].includes(item.severity)
      || typeof item.type !== "string" || !Number.isSafeInteger(item.reservationId))) {
    throw new Error("Invalid operations attention list");
  }
  return data.items;
}

export async function readDashboard(
  role: DashboardRole,
  day: string,
  refresh: boolean,
  onInitialPanel: (partial: Partial<DashboardData>) => void,
): Promise<DashboardData> {
  const workspaceRequest = role === "ADMIN"
    ? readPanel<{ totals: MoneySnapshot }, RoleData>(
        `/api/admin/statistics/money?from=${day}&to=${day}&granularity=day`, 15_000, refresh,
        data => {
          if (!data?.totals || !Number.isFinite(data.totals.totalIncome)) throw new Error("Invalid money totals");
          return { role, money: { ...data.totals, day } };
        },
      )
    : readPanel<CashierShiftSnapshot, RoleData>("/api/accounting/cashier-shifts/current", 5_000, refresh, data => {
        if (data != null && !data.shiftCode) throw new Error("Invalid cashier shift");
        return { role, shift: data ?? null };
      });

  // First paint is independent per panel. A refresh publishes only the completed group.
  const [summary, attention, workspace] = await Promise.all([
    readPanel("/api/operations/summary", 10_000, refresh, parseSummary).then(panel => {
      if (!refresh) onInitialPanel({ summary: panel });
      return panel;
    }),
    readPanel("/api/operations/attention", 10_000, refresh, parseAttention).then(panel => {
      if (!refresh) onInitialPanel({ attention: panel });
      return panel;
    }),
    workspaceRequest.then(panel => {
      if (!refresh) onInitialPanel({ workspace: panel });
      return panel;
    }),
  ]);
  return { summary, attention, workspace };
}
