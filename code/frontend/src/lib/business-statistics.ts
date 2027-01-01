export type StatisticsGranularity = "day" | "week" | "month";
export type FinanceWorkspaceView = "overview" | "cashier";

export type MoneyBreakdown = {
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

export type InvoiceSummary = {
  recognizedRevenue: number;
  invoiceCount: number;
};

export type MoneyPeriod = {
  period: string;
  periodEndExclusive: string;
  amounts: MoneyBreakdown;
  invoices?: InvoiceSummary;
};

export type MoneyReport = {
  from: string;
  to: string;
  timezone: string;
  granularity: StatisticsGranularity;
  totals: MoneyBreakdown;
  invoices?: InvoiceSummary;
  periods: MoneyPeriod[];
  unmatchedTransferCount: number;
  unmatchedTransferReviewCount?: number;
  pendingUnmatchedRefundCount?: number;
  unmatchedTransferAmount: number;
  generatedAtUtc: string;
};

export type ReservationMoneyEntry = {
  reservationId: number;
  reservationCode: string;
  reservationStatus: string;
  amounts: MoneyBreakdown;
  lastMovementAtUtc: string;
  period?: string;
  periodEndExclusive?: string;
};

export type ReservationMoneyPage = {
  content: ReservationMoneyEntry[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
};

export type MoneyMetric = "INCOME" | "REFUND" | "NET";
export type ReportMetric = MoneyMetric | "REVENUE";

// A completed refund of an unmatched transfer has no booking to open.
export type MovementEntry = ReservationMoneyEntry | {
  reservationId: null;
  unlinkedRefundCode: string;
  amounts: MoneyBreakdown;
  lastMovementAtUtc: string;
};

export function movementValues(metric: MoneyMetric, amounts: MoneyBreakdown) {
  switch (metric) {
    case "INCOME":
      return { first: amounts.cashIncome, second: amounts.transferIncome, total: amounts.totalIncome };
    case "REFUND":
      return { first: amounts.cashRefund, second: amounts.transferRefund, total: amounts.totalRefund };
    case "NET":
      return { first: amounts.totalIncome, second: amounts.totalRefund, total: amounts.netRevenue };
  }
}

export type StatisticsKpi = {
  current: number;
  previous: number;
  changePercent: number | null;
};

export type StatisticsOverview = {
  range: { from: string; to: string; timezone: string };
  recognizedRevenue: StatisticsKpi;
  bookings: StatisticsKpi;
  occupancyRate: StatisticsKpi;
  adr: StatisticsKpi;
  revPar: StatisticsKpi;
  grossCashInflow: number;
  acceptedCashInflow: number;
  refundOutflow: number;
  netCashFlow: number;
  outstandingReceivables: number;
  customerDeposits: number;
  refundPayable: number;
  dataQuality: {
    paymentCompleteness: string;
    occupancyAccuracy: string;
    legacyUnreconciledPaymentCount: number;
    legacyUnreconciledPaymentAmount: number;
    unmatchedCashInEventCount: number;
    unmatchedCashInAmount: number;
    unclassifiedCashOutEventCount: number;
    unclassifiedCashOutAmount: number;
    warnings: string[];
  };
  generatedAtUtc: string;
};

export type RevenuePoint = {
  period: string;
  periodEndExclusive: string;
  recognizedRevenue: number;
  roomRevenue: number;
  addOnServiceRevenue: number;
  otherRevenue: number;
  additionalFee: number;
  lateCheckoutFee: number;
  discountAmount: number;
  taxAmount: number;
  invoiceCount: number;
  grossCashInflow: number;
  acceptedCashInflow: number;
  refundOutflow: number;
  netCashFlow: number;
  unmatchedCashInflow: number;
  unmatchedCashInEventCount: number;
  legacyUnreconciledPaymentAmount: number;
  legacyUnreconciledPaymentCount: number;
};

export type CashFlowPoint = {
  period: string;
  periodEndExclusive: string;
  grossCashInflow: number;
  acceptedPaymentAmount: number;
  unacceptedReceivedAmount: number;
  refundOutflow: number;
  netCashFlow: number;
  unmatchedCashInflow: number;
  unclassifiedCashOutflow: number;
  netBankMovement: number;
  paymentCount: number;
  unmatchedCashInEventCount: number;
  refundCount: number;
  unclassifiedCashOutEventCount: number;
  legacyUnreconciledPaymentAmount: number;
  legacyUnreconciledPaymentCount: number;
};

export type BookingPoint = {
  period: string;
  periodEndExclusive: string;
  total: number;
  paymentPending: number;
  draft: number;
  confirmed: number;
  cancellationPending: number;
  cancelled: number;
  checkedIn: number;
  checkedOut: number;
  noShow: number;
};

export type OccupancyPoint = {
  period: string;
  periodEndExclusive: string;
  soldRoomHours: number;
  availableRoomHours: number;
  roomNightEquivalents: number;
  availableRoomNightEquivalents: number;
  occupancyRate: number;
  allocatedRoomRevenue: number;
  adr: number;
  revPar: number;
  dataQuality: string;
};

export type RoomTypePerformance = {
  roomTypeId: number;
  roomTypeCode: string;
  roomTypeName: string;
  bookingCount: number;
  reservedRoomQuantity: number;
  soldRoomHours: number;
  availableRoomHours: number;
  occupancyRate: number;
  recognizedRoomRevenue: number;
  extraGuestRevenue: number;
  adr: number;
  revPar: number;
  dataQuality: string;
};

export type LedgerEntry = {
  entryKey: string;
  eventType:
    | "CASH_IN"
    | "UNMATCHED_CASH_IN"
    | "REFUND_OUT"
    | "UNCLASSIFIED_CASH_OUT"
    | "REVENUE_RECOGNIZED"
    | string;
  occurredAtUtc: string;
  occurredAtLocal: string;
  reservationCode?: string;
  reference?: string;
  provider?: string;
  status?: string;
  amount: number;
  direction: "IN" | "OUT" | "RECOGNIZED" | string;
  dataQuality: string;
  description: string;
};

export type LedgerPage = {
  content: LedgerEntry[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
};

export type ReservationRevenueEntry = {
  period: string;
  periodEndExclusive: string;
  reservationId: number;
  reservationCode: string;
  reservationStatus: string;
  plannedCheckIn: string;
  plannedCheckOut: string;
  actualCheckIn?: string;
  actualCheckOut?: string;
  invoiceNumber: string;
  issuedAtUtc: string;
  issuedAtLocal: string;
  settlementStatus?: string;
  pricingVersion?: string;
  roomCharge: number;
  extraGuestCharge: number;
  addOnServiceAmount: number;
  additionalFee: number;
  lateCheckoutFee: number;
  otherRevenue: number;
  discountAmount: number;
  taxAmount: number;
  recognizedRevenue: number;
  grossCashInflow: number;
  acceptedCashInflow: number;
  refundOutflow: number;
  netCashFlow: number;
  dataQuality: string;
};

export type ReservationRevenuePage = {
  content: ReservationRevenueEntry[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
};

const hotelCalendar = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Asia/Ho_Chi_Minh", year: "numeric", month: "2-digit", day: "2-digit",
});

export const toDateInputValue = (date: Date) => {
  const parts = Object.fromEntries(hotelCalendar.formatToParts(date).map(({ type, value }) => [type, value]));
  return `${parts.year}-${parts.month}-${parts.day}`;
};

export const statisticsPreset = (days: number, today = new Date()) => {
  const to = toDateInputValue(today);
  // Subtract calendar days independently of the operator's timezone and DST.
  const from = new Date(`${to}T00:00:00Z`);
  from.setUTCDate(from.getUTCDate() - Math.max(1, days) + 1);
  return { from: from.toISOString().slice(0, 10), to };
};

export const monthToDatePreset = (today = new Date()) => {
  const to = toDateInputValue(today);
  return { from: to.slice(0, 8) + "01", to };
};

export const suggestedStatisticsGranularity = (
  period: { from: string; to: string },
): StatisticsGranularity => {
  const from = new Date(`${period.from}T00:00:00`);
  const to = new Date(`${period.to}T00:00:00`);
  const days = Math.max(1, Math.round((to.getTime() - from.getTime()) / 86_400_000) + 1);
  if (days <= 45) return "day";
  if (days <= 240) return "week";
  return "month";
};

export const financeWorkspaceFromQuery = (value: string | null): FinanceWorkspaceView =>
  value === "cashier" || value === "operations"
    ? "cashier"
    : "overview";

export const apiData = <T>(response: { data?: { data?: T } }): T => {
  if (response.data?.data === undefined) {
    throw new Error("Phản hồi API thống kê không có dữ liệu");
  }
  return response.data.data;
};
