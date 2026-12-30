/* eslint-disable @next/next/no-img-element */
"use client";
import CashHandover, { type CashInfo } from "@/components/refunds/CashHandover";
import { CancellationRecipient } from "@/components/refunds/CancellationRecipient";
import { DebitReview } from "@/components/refunds/DebitReview";
import { keepReviewOpen, reviewOnTicket, type BankDebitReview } from "@/lib/debit-review";
import { cancellationCheck, type RecipientDraft } from "@/lib/cancellation-payee";
import { VerifyRecipient, type PayoutInfo } from "@/components/refunds/VerifyRecipient";
import { browserSession } from '@/lib/browser-storage';
import { useRouter } from "next/navigation";
import { createSearchMatcher } from "@/lib/search-text";
import { suggestReadyRooms } from "@/lib/check-in-room-options";

import { useReceiptUrl } from "@/lib/use-receipt-url";

import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import dynamic from "next/dynamic";
import Link from "next/link";
import { checkoutIssue, checkoutIssueLabels, checkoutReason, formatVND } from "@/lib/checkout-reconciliation";
import { apiClient, cachedGet, getApiErrorCode, getApiErrorStatus, invalidateGetCache } from "@/lib/api";
import Toast from "@/components/UI/Toast";
import CancellationOperationsModal from "@/components/reservations/CancellationOperationsModal";
import { RecipientVersionEye, SavedRefundAccounts } from "@/components/refunds/RefundAccountEye";
import ReportWrongAccount from "@/components/refunds/ReportWrongAccount";
import CorrectionEmailStatus, { type CorrectionEmail, refundTime } from "@/components/refunds/CorrectionEmailStatus";
import ViewportModal, { activeModalPanel, restoreModalTrigger } from "@/components/UI/ViewportModal";
import type { ReservationInvoice } from "@/components/reservations/ReservationInvoiceModal";
import { MatchLookup, SePayReviewQueue, useReviewQueue, type SePayActionKind, type SePayReviewEvent } from "./SePayReviewQueue";
import StayActionModal from "./StayActionModal";
import { type ReservationAction, ReservationActions, ReservationIcon } from "./ReservationAction";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import type { RefundDestinationStatus, RefundRoute } from "@/components/refunds/RefundRecipientForm";
import type { CustomerRefund } from "@/components/refunds/RefundProgressCard";
import DateTimeField from "@/components/forms/DateTimeField";
import ImageUploadField from "@/components/UI/ImageUploadField";
import type { UploadedImage } from "@/lib/image-upload";
import { useDashboardRole } from "@/hooks/use-dashboard-role";
import {
  clearIdempotencyKey,
  getOrCreateIdempotencyKey,
} from "@/lib/idempotency";
import {
  DashboardFilterPanel,
  DashboardSearchField,
  DashboardSelectField,
  FilterQuickButton,
} from "@/components/dashboard/DashboardFilterPanel";
import { calculateSelectedGuestCapacity, normalizeGuestCapacity } from "@/lib/guest-capacity";
import BookingAddOnSelector from "@/components/add-on-services/BookingAddOnSelector";
import ReservationServicesPanel from "@/components/add-on-services/ReservationServicesPanel";
import {
  type AddOnSelection,
  type AddOnServiceItem,
  type ReservationServiceItem,
  chargeableNights,
  getAddOnCatalog,
  isOperationalServiceQueueReservation,
} from "@/lib/add-on-services";
import {
  DashboardTimeGrouping,
  DashboardTimeScope,
  formatDashboardTimeGroupLabel,
  groupByCalendarTime,
  matchesIntervalTimeScope,
} from "@/lib/dashboard-time";
import DashboardTimeGroupingControl from "@/components/dashboard/DashboardTimeGroupingControl";

const ReservationInvoiceModal = dynamic(
  () => import("@/components/reservations/ReservationInvoiceModal"),
  { ssr: false },
);
import DeskPaymentQr, { type DeskQr } from "./DeskPaymentQr";
import CheckoutTenderDialog, { type Tender } from "@/components/reservations/CheckoutTenderDialog";
import CheckoutTenderActions from "@/components/reservations/CheckoutTenderActions";
import StayCheckout from "@/components/reservations/StayCheckout";
const RoomDepartureModal = dynamic(() => import("@/components/reservations/RoomDepartureModal"), { ssr: false });

type ReservationStatus = "DRAFT" | "PAYMENT_PENDING" | "CONFIRMED" | "CANCELLATION_PENDING" | "CANCELLED" | "CHECKED_IN" | "CHECKED_OUT" | "NO_SHOW";
type PaymentFilter = "ALL" | "UNPAID" | "PARTIAL" | "PAID";

interface ReservationRoomType {
  id: number;
  roomTypeId: number;
  roomTypeName: string;
  roomTypeNameEn?: string;
  quantity: number;
  includedGuestsPerRoom?: number;
  maxGuestsPerRoom?: number;
  extraGuestPricePerCycle?: number;
  subtotal?: number;
  plannedRoomCharge?: number;
  actualRoomCharge?: number;
  plannedExtraGuestCharge?: number;
  extraGuestCharge?: number;
  plannedSubtotal?: number;
  actualSubtotal?: number;
  appliedPackage?: "HOURLY" | "OVERNIGHT" | "DAILY";
  roomHold?: {
    id: number;
    expiresAt: string;
    status: "ACTIVE" | "CONVERTED" | "RELEASED" | "EXPIRED";
  };
}

interface ReservationRoomAssignment {
  id: number;
  reservationRoomTypeId: number;
  roomId?: number;
  roomName?: string;
  status?: string;
}

interface AssignedRoomGroup {
  key: string;
  label: string;
  roomNames: string[];
}

export interface ReservationItem {
  id: number;
  reservationCode: string;
  pricingVersion?: "LEGACY_V1" | "MOTEL_PACKAGE_V2";
  displayPackageSummary?: "HOURLY" | "OVERNIGHT" | "DAILY";
  customerId?: number;
  customerName?: string;
  checkIn: string;
  checkOut: string;
  actualCheckIn?: string;
  actualCheckOut?: string;
  lateCheckoutFee?: number;
  totalAmount: number;
  actualTotalAmount?: number;
  projectedTotalAmount?: number;
  plannedTotalAmount?: number;
  plannedRoomCharge?: number;
  actualRoomCharge?: number;
  plannedExtraGuestCharge?: number;
  extraGuestCharge?: number;
  postCommitmentRoomIncrease?: number;
  plannedAddOnServiceAmount?: number;
  paidAmount?: number;
  status: ReservationStatus;
  note?: string;
  cancellationReason?: string;
  rejectedByStaff?: boolean;
  cancellationRefundPending?: boolean;
  cancellationFee?: number;
  refundableAmount?: number;
  earlyCheckoutAdjustment?: number;
  checkoutAdditionalFee?: number;
  guestCount: number;
  inHouseGuestCount?: number;
  noShowEligible?: boolean;
  noShowEligibleAt?: string;
  refundRoute?: RefundRoute;
  refundDestinationStatus?: RefundDestinationStatus;
  refundBankSummary?: string;
  refunds?: CustomerRefund[];
  roomTypes?: ReservationRoomType[];
  rooms?: ReservationRoomAssignment[];
  addOnServiceAmount?: number;
  services?: ReservationServiceItem[];
}

interface WalkInOperationResponse {
  reservationCreated: boolean;
  reservation: ReservationItem;
  paymentCreationStatus: "NOT_REQUESTED" | "NOT_CREATED" | "PENDING" | "SUCCESS" | "FAILED" | "CANCELLED";
  paymentInstructions?: PaymentUrlPayload;
  paymentError?: string;
}

interface RoomItem {
  id: number;
  roomName: string;
  roomTypeId: number;
  roomTypeName: string;
  roomTypeNameEn?: string;
  status: string;
  cleaningStatus: string;
  maxGuestsPerRoom?: number;
}

interface WalkInPriceOverrideDraft {
  enabled: boolean;
  amount: string;
  reasonCode: string;
  note: string;
}

interface FinalPayment {
  reservationId: number;
  paymentRevision?: string;
  reservationVersion?: number;
  pendingWholeStayAmount?: number;
  qrMismatch?: boolean;
  outdatedCheckoutRefundId?: string;
  checkoutPayoutNeedsReview?: boolean;
  calculatedAt?: string;
  pricingVersion?: "LEGACY_V1" | "MOTEL_PACKAGE_V2";
  totalAmount: number;
  roomCharge: number;
  plannedRoomCharge: number;
  roomChargeLines?: CheckoutRoomChargeLine[];
  extraGuestCharge?: number;
  extraGuestLines?: CheckoutExtraGuestChargeLine[];
  postCommitmentRoomIncrease?: number;
  paidAmount: number;
  remainingAmount: number;
  privateSurplus?: number;
  lateCheckoutFee?: number;
  refundableAmount?: number;
  earlyCheckoutAdjustment?: number;
  checkoutAdditionalFee?: number;
  addOnServiceAmount?: number;
  fullyPaid: boolean;
  reconciliationStatus: "MATCHED" | "MISMATCH";
  blockingReasons: string[];
  reservedRefundAmount: number;
  uncoveredRefundAmount: number;
  previousRefundChannels?: string[];
  paymentPending: boolean;
  roomFolioInProgress?: boolean;
  refundPending: boolean;
}

interface CheckoutRoomChargeCycle {
  sequence: number;
  appliedPackage: "HOURLY" | "OVERNIGHT" | "DAILY";
  transitionReason?: string;
  billableStart: string;
  billableEnd: string;
  includedCheckout?: string;
  billableMinutes: number;
  chargedExtraUnits: number;
  unitPrice: number;
  roomQuantity: number;
  amount: number;
}

interface CheckoutRoomChargeLine {
  reservationRoomTypeId: number;
  roomTypeId: number;
  roomTypeName: string;
  roomTypeNameEn?: string;
  roomQuantity: number;
  actualGuestCount: number;
  appliedPackage: "HOURLY" | "OVERNIGHT" | "DAILY";
  transitionReason?: string;
  billableMinutes: number;
  firstBlockMinutes: number;
  firstBlockPrice: number;
  extraUnitMinutes: number;
  extraUnitPrice: number;
  graceMinutes: number;
  overnightPrice: number;
  dailyPrice: number;
  cycleSubtotal: number;
  pricingAdjustment: number;
  amount: number;
  cycles: CheckoutRoomChargeCycle[];
}

interface CheckoutExtraGuestChargeLine {
  reservationRoomTypeId: number;
  roomTypeId: number;
  roomTypeName: string;
  roomTypeNameEn?: string;
  roomQuantity: number;
  actualGuestCount: number;
  includedGuestsPerRoom: number;
  includedGuestCapacity: number;
  maxGuestsPerRoom: number;
  extraGuestCount: number;
  packageCycles: number;
  extraGuestPricePerCycle: number;
  amount: number;
}

interface CheckoutReconciliationApi {
  reservationId: number;
  paymentRevision?: string;
  reservationVersion?: number;
  pendingWholeStayAmount?: number;
  qrMismatch?: boolean;
  outdatedCheckoutRefundId?: string;
  checkoutPayoutNeedsReview?: boolean;
  calculatedAt?: string;
  requiredAmount: number;
  acceptedAmount: number;
  reservedRefundAmount: number;
  uncoveredRefundAmount: number;
  previousRefundChannels?: string[];
  outstandingAmount: number;
  privateSurplus?: number;
  deltaAmount: number;
  pricingVersion?: "LEGACY_V1" | "MOTEL_PACKAGE_V2";
  plannedRoomCharge?: number;
  actualRoomCharge?: number;
  roomChargeLines?: CheckoutRoomChargeLine[];
  extraGuestCharge?: number;
  extraGuestLines?: CheckoutExtraGuestChargeLine[];
  postCommitmentRoomIncrease?: number;
  lateCheckoutFee?: number;
  earlyCheckoutAdjustment?: number;
  checkoutAdditionalFee?: number;
  addOnServiceAmount?: number;
  paymentPending: boolean;
  roomFolioInProgress?: boolean;
  refundPending: boolean;
  status: "MATCHED" | "MISMATCH";
  blockingReasons: string[];
}

interface ReservationAuditItem {
  id: number;
  action: string;
  actorName: string;
  actorRole: string;
  details?: string;
  riskLevel?: "NORMAL" | "MEDIUM" | "HIGH" | "CRITICAL";
  targetType?: string;
  targetId?: string;
  oldValue?: Record<string, unknown>;
  newValue?: Record<string, unknown>;
  detail?: Record<string, unknown>;
  occurredAtUtc: string;
}

interface PendingRefund extends CashInfo {
  debitHistory?: boolean;
  debitReviewRequired?: boolean;
  payoutReconciliationRequired?: boolean;
  cashClaimedBy?: string;
  originalPayerId?: number;
  originalPayerName?: string;
  refundDetail?: { role?: string; recipientId?: number; recipientName?: string };
  cashReleaseAllowed?: boolean;
  refundVersion?: number;
  refundId: string;
  transactionId: string;
  transactionReference?: string;
  providerTransactionId?: string;
  bookingId: number | null;
  reservationCode?: string;
  originalProvider?: "CASH" | "SEPAY";
  refundProvider?: "CASH" | "SEPAY";
  refundChannel?: "MANUAL_BANK_TRANSFER" | "CASH_AT_COUNTER";
  status: "AWAITING_CUSTOMER_INFO" | "READY_FOR_MANUAL_TRANSFER" | "REQUESTED" | "PROCESSING" | "SUCCEEDED" | "FAILED" | "MANUAL_REVIEW";
  amount: number;
  expectedAmount?: number;
  requestId?: string;
  refundCode?: string;
  refundTransactionId?: string;
  bankReferenceCode?: string;
  completionMethod?: "SEPAY_WEBHOOK" | "MANUAL_FALLBACK" | "CASH_HANDOVER" | "LEGACY";
  responseCode?: string;
  transactionStatus?: string;
  message?: string;
  requestedAt?: string;
  updatedAt?: string;
  canRetry?: boolean;
  recipientStatus?: RefundDestinationStatus | "REJECTED" | "SUPERSEDED";
  recipientBankName?: string;
  recipientBankCode?: string;
  recipientAccountMasked?: string;
  manualTransferReference?: string;
  manualTransferredAt?: string;
  recipientRequired?: boolean;
  canCompleteManually?: boolean;
  canCompleteCash?: boolean;
  awaitingBankConfirmation?: boolean;
  awaitingStaffConfirmation?: boolean;
  manualFallbackAvailableAtUtc?: string;
  manualFallbackOpenedAtUtc?: string;
  manualFallbackOpenedBy?: string;
  manualFallbackReason?: string;
}

interface SePayRecoveryCandidate {
  transactionId: string;
  bookingId: number;
  reservationCode: string;
  transactionReference: string;
  status: "PENDING" | "CANCELLED" | "FAILED";
  purpose?: string;
  amount: number;
  createdAt?: string;
}

type RefundMethodContext = "CANCELLATION" | "CHECKOUT";
type CancellationDecision = "approve_refund" | "approve_no_refund" | "reject";

type ConfirmAction =
  | { kind: "CONFIRM_RESERVATION"; reservation: ReservationItem }
  | { kind: "CANCELLATION_DECISION"; reservation: ReservationItem; decision: CancellationDecision }
  | { kind: "NO_SHOW"; reservation: ReservationItem }
  | { kind: "CASH_REFUND"; refund: PendingRefund; preview?: boolean };

type ManualRefundTarget = Pick<PendingRefund, "refundId" | "refundCode" | "refundChannel" | "reservationCode" | "bookingId" | "amount">;

const refundStatusLabels: Record<PendingRefund["status"], [string, string]> = {
  AWAITING_CUSTOMER_INFO: ["Chờ tài khoản nhận tiền", "Awaiting bank details"],
  READY_FOR_MANUAL_TRANSFER: ["Chờ chuyển khoản", "Awaiting transfer"],
  REQUESTED: ["Chờ hoàn tiền", "Awaiting refund"],
  PROCESSING: ["Đang xử lý", "In progress"],
  SUCCEEDED: ["Đã hoàn tiền", "Refund completed"],
  FAILED: ["Hoàn tiền thất bại", "Refund failed"],
  MANUAL_REVIEW: ["Cần kiểm tra", "Needs review"],
};

interface ManualRefundDetails extends PayoutInfo {
  debitReview?: BankDebitReview;
  debitRevision?: number;
  earlierTransferOnly?: boolean;
  refundId: string;
  refundVersion: number;
  reservationId: number;
  reservationCode?: string;
  amount: number;
  expectedAmount: number;
  refundCode: string;
  status: PendingRefund["status"];
  canonicalStatus?: string;
  recipientId: string;
  recipientVersion: number;
  recipientStatus: RefundDestinationStatus | "REJECTED" | "SUPERSEDED";
  bankCode: string;
  bankName: string;
  accountNumber: string;
  accountHolderName: string;
  transferContent?: string;
  refundQrCodeUrl?: string;
  payoutStartRequired?: boolean;
  waitingForRecipientCorrection?: boolean;
  correctionEmail?: CorrectionEmail | null;
  bankDebitReported?: boolean;
  canRequestRecipientCorrection?: boolean;
  recipientCorrectionUnderReview?: boolean;
  payoutStartedAt?: string;
  payoutReconciliationRequired?: boolean;
  payoutHandledByAnotherOperator?: boolean;
  otherScreen?: boolean;
  mayReportUnknown?: boolean;
  proofAssetId?: number;
  proofImageUrl?: string;
  proofContentType?: string;
  awaitingBankConfirmation?: boolean;
  awaitingStaffConfirmation?: boolean;
  bankConfirmedAtUtc?: string;
  fallbackAvailableAtUtc?: string;
  fallbackAvailable?: boolean;
  fallbackOpened?: boolean;
  fallbackOpenedBy?: string;
  fallbackOpenedAtUtc?: string;
  fallbackReason?: string;
  completedAt?: string;
  confirmedBy?: string;
  transferredAt?: string;
  completionMethod?: PendingRefund["completionMethod"];
  bankReferenceCode?: string;
}

function attachedReceipt(details: ManualRefundDetails): UploadedImage | null {
  if (!details.proofAssetId || !details.proofImageUrl || !details.proofContentType?.startsWith("image/")) return null;
  return { assetId: details.proofAssetId, url: details.proofImageUrl, contentType: details.proofContentType };
}

interface PayoutConfig {
  payoutMode?: "MANUAL" | "AUTOMATIC";
  configured?: boolean;
  bankCode?: string;
  bankName?: string;
  accountName?: string;
  accountNumberMasked?: string;
  automaticTransferEnabled?: boolean;
}

interface CheckInGuestDraft {
  fullName: string;
  phone: string;
  email: string;
  idCardNumber: string;
  idCardType: "CCCD" | "CMND" | "PASSPORT";
  nationality: string;
  isPrimary: boolean;
}

interface CheckInRoomDraft {
  key: string;
  reservationRoomId?: number;
  roomTypeId: number;
  roomTypeName: string;
  roomTypeNameEn?: string;
  includedGuestsPerRoom: number;
  maxGuestsPerRoom: number;
  extraGuestPricePerCycle: number;
  roomId: string;
  guests: CheckInGuestDraft[];
}

interface PaymentUrlPayload {
  bookingId?: number;
  expectedAmount?: number;
  status?: string;
  expiresAtUtc?: string;
  qrCodeUrl?: string;
  paymentUrl?: string;
  payment_url?: string;
  transactionId?: string;
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null;

const toData = <T,>(response: { data?: unknown }): T => {
  const payload = response.data;
  return (isRecord(payload) && "data" in payload ? payload.data : payload) as T;
};

const getApiErrorMessage = (error: unknown, fallback: string) => {
  if (!isRecord(error) || !("response" in error) || !isRecord(error.response)) return fallback;
  const responseData = error.response.data;
  if (!isRecord(responseData)) return fallback;
  const validationErrors = Array.isArray(responseData.errors)
    ? responseData.errors.filter((item): item is string => typeof item === "string" && Boolean(item.trim()))
    : [];
  if (validationErrors.length > 0) return validationErrors.join(" · ");
  return typeof responseData.message === "string" ? responseData.message : fallback;
};

const getApiValidationMessages = (error: unknown): string[] => {
  if (!isRecord(error) || !("response" in error) || !isRecord(error.response)) return [];
  const responseData = error.response.data;
  if (!isRecord(responseData) || !Array.isArray(responseData.errors)) return [];
  return responseData.errors.filter(
    (item): item is string => typeof item === "string" && Boolean(item.trim()),
  );
};

const linkedReservationClass = "bg-amber-50/80 [.hotel-dark-mode_&]:bg-[var(--hotel-mist)] shadow-[inset_4px_0_0_#B8944F]";
const timeGroupLabelClass = "text-[11px] font-black uppercase tracking-[0.12em] text-[#80632F] [.hotel-dark-mode_&]:text-[#E3C88F]";

const formatDate = (value?: string) => {
  if (!value) return "-";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  return date.toLocaleString("vi-VN", {
    day: "2-digit",
    month: "2-digit",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
};

const stayPackageLabel = (
  value: "HOURLY" | "OVERNIGHT" | "DAILY",
  localize: (vi: string, en: string) => string,
) => ({
  HOURLY: localize("Nghỉ giờ", "Hourly"),
  OVERNIGHT: localize("Qua đêm", "Overnight"),
  DAILY: localize("Ngày đêm", "Daily"),
}[value]);

const pricingReasonLabel = (
  reason: string | undefined,
  localize: (vi: string, en: string) => string,
) => ({
  HOURLY_WINDOW: localize("Thời lượng nằm trong khung nghỉ giờ", "Duration fits the hourly window"),
  OVERNIGHT_WINDOW: localize("Thời gian lưu trú đi qua khung qua đêm", "Stay crosses the overnight window"),
  DAILY_DURATION: localize("Thời lượng đạt ngưỡng ngày đêm", "Duration reaches the daily threshold"),
  PRICE_CAP: localize("Tổng giá giờ chạm trần giá ngày đêm", "Hourly total reached the daily price cap"),
  EXTENSION: localize("Có thời gian lưu trú phát sinh", "Stay extension was added"),
  ACTUAL_CHECKOUT: localize("Tính lại theo thời điểm trả phòng thực tế", "Recalculated at actual checkout"),
  INITIAL_QUOTE: localize("Áp dụng báo giá đã khóa khi tạo đơn", "Applied the quote snapshotted at booking"),
  ADMIN_APPROVED_ADJUSTMENT: localize("Điều chỉnh đã được quản trị viên phê duyệt", "Administrator-approved adjustment"),
}[reason || ""] || localize("Theo chính sách giá đã khóa của đơn", "Based on the reservation's snapshotted pricing policy"));

const cycleFormula = (
  line: CheckoutRoomChargeLine,
  cycle: CheckoutRoomChargeCycle,
  localize: (vi: string, en: string) => string,
) => {
  const duration = `${Math.floor(cycle.billableMinutes / 60)}h ${cycle.billableMinutes % 60}m`;
  const extraUnitLabel = line.extraUnitMinutes === 60
    ? localize("giờ thêm", "extra hours")
    : localize(`đơn vị ${line.extraUnitMinutes} phút`, `${line.extraUnitMinutes}-minute units`);
  if (cycle.appliedPackage === "HOURLY") {
    const baseDuration = line.firstBlockMinutes % 60 === 0
      ? localize(`${line.firstBlockMinutes / 60} giờ đầu`, `First ${line.firstBlockMinutes / 60} hours`)
      : localize(`${line.firstBlockMinutes} phút đầu`, `First ${line.firstBlockMinutes} minutes`);
    const extraAmount = cycle.chargedExtraUnits * line.extraUnitPrice;
    if (cycle.chargedExtraUnits === 0) {
      return localize(
        `${baseDuration}: ${formatVND(line.firstBlockPrice)} → tổng ${formatVND(cycle.unitPrice)}/phòng`,
        `${baseDuration}: ${formatVND(line.firstBlockPrice)} → total ${formatVND(cycle.unitPrice)}/room`,
      );
    }
    return localize(
      `${baseDuration}: ${formatVND(line.firstBlockPrice)} + ${cycle.chargedExtraUnits} ${extraUnitLabel} × ${formatVND(line.extraUnitPrice)} = ${formatVND(extraAmount)} → tổng ${formatVND(cycle.unitPrice)}/phòng`,
      `${baseDuration}: ${formatVND(line.firstBlockPrice)} + ${cycle.chargedExtraUnits} ${extraUnitLabel} × ${formatVND(line.extraUnitPrice)} = ${formatVND(extraAmount)} → total ${formatVND(cycle.unitPrice)}/room`,
    );
  }
  if (cycle.appliedPackage === "OVERNIGHT") {
    const extraAmount = cycle.chargedExtraUnits * line.extraUnitPrice;
    if (cycle.chargedExtraUnits === 0) {
      return localize(
        `Gói qua đêm: ${formatVND(line.overnightPrice)} → tổng ${formatVND(cycle.unitPrice)}/phòng`,
        `Overnight package: ${formatVND(line.overnightPrice)} → total ${formatVND(cycle.unitPrice)}/room`,
      );
    }
    return localize(
      `Gói qua đêm: ${formatVND(line.overnightPrice)} + ${cycle.chargedExtraUnits} ${extraUnitLabel} ngoài gói × ${formatVND(line.extraUnitPrice)} = ${formatVND(extraAmount)} → tổng ${formatVND(cycle.unitPrice)}/phòng`,
      `Overnight package: ${formatVND(line.overnightPrice)} + ${cycle.chargedExtraUnits} out-of-package ${extraUnitLabel} × ${formatVND(line.extraUnitPrice)} = ${formatVND(extraAmount)} → total ${formatVND(cycle.unitPrice)}/room`,
    );
  }
  if (cycle.transitionReason === "PRICE_CAP") {
    const hourlyRaw = line.firstBlockPrice + cycle.chargedExtraUnits * line.extraUnitPrice;
    return localize(
      `Giá giờ dự kiến ${formatVND(line.firstBlockPrice)} + ${cycle.chargedExtraUnits} ${extraUnitLabel} × ${formatVND(line.extraUnitPrice)} = ${formatVND(hourlyRaw)}, chạm trần nên áp giá ngày đêm ${formatVND(line.dailyPrice)}/phòng`,
      `Hourly calculation ${formatVND(line.firstBlockPrice)} + ${cycle.chargedExtraUnits} ${extraUnitLabel} × ${formatVND(line.extraUnitPrice)} = ${formatVND(hourlyRaw)}; the daily cap applies at ${formatVND(line.dailyPrice)}/room`,
    );
  }
  return localize(
    `1 chu kỳ ngày đêm (${duration}): ${formatVND(line.dailyPrice)} → tổng ${formatVND(cycle.unitPrice)}/phòng`,
    `1 daily cycle (${duration}): ${formatVND(line.dailyPrice)} → total ${formatVND(cycle.unitPrice)}/room`,
  );
};

const cycleSignature = (cycle: CheckoutRoomChargeCycle) => [
  cycle.appliedPackage,
  cycle.transitionReason || "",
  cycle.billableMinutes,
  cycle.chargedExtraUnits,
  cycle.unitPrice,
  cycle.roomQuantity,
  cycle.amount,
].join("|");

const groupConsecutiveChargeCycles = (cycles: CheckoutRoomChargeCycle[]) => cycles.reduce<
  Array<{ cycles: CheckoutRoomChargeCycle[] }>
>((groups, cycle) => {
  const previous = groups.at(-1);
  if (previous && cycleSignature(previous.cycles[0]) === cycleSignature(cycle)) {
    previous.cycles.push(cycle);
  } else {
    groups.push({ cycles: [cycle] });
  }
  return groups;
}, []);

const REFUND_AUDIT_LABELS: Record<string, [string, string]> = {
  status: ["Trạng thái", "Status"], attempts: ["Số lần gửi", "Delivery attempts"],
  changeReason: ["Lý do cập nhật biên lai", "Reason for receipt change"], refundCode: ["Mã hoàn tiền", "Refund code"],
  refundAmount: ["Số tiền hoàn (VND)", "Refund amount (VND)"], transferredAt: ["Thời điểm chuyển", "Transfer time"],
  confirmedBy: ["Người xác nhận", "Confirmed by"], completedAt: ["Thời điểm xác nhận", "Confirmation time"],
  fallbackReason: ["Lý do xử lý dự phòng", "Reason for manual processing"], fallbackOpenedBy: ["Người mở dự phòng", "Opened by"],
  fallbackOpenedAt: ["Thời điểm mở dự phòng", "Manual review opened at"],
  bankConfirmedAt: ["Thời điểm ngân hàng ghi nhận", "Bank posting time"], bankReferenceCode: ["Mã tham chiếu ngân hàng", "Bank reference"],
};

function AuditReceiptLink({ value, label }: { value?: Record<string, unknown>; label: string }) {
  const path = typeof value?.proofAssetId === "number" ? "/api/refund-proofs/" + value.proofAssetId : undefined;
  const url = useReceiptUrl(path);
  if (!url?.startsWith("blob:")) return null;
  return <a href={url} target="_blank" rel="noreferrer" className="inline-flex min-h-10 items-center text-sm font-bold text-sky-800 underline underline-offset-4">{label}</a>;
}

const formatAuditValue = (value: unknown): string => {
  if (value === null || value === undefined || value === "") return "—";
  if (typeof value === "boolean") return value ? "Có" : "Không";
  if (typeof value === "number") return value.toLocaleString("vi-VN");
  if (Array.isArray(value)) return value.map(formatAuditValue).join(", ");
  if (typeof value === "object") return Object.entries(value as Record<string, unknown>)
    .map(([key, item]) => `${key}: ${formatAuditValue(item)}`)
    .join(" · ");
  return String(value);
};

const formatDateTimeLocal = (date: Date) => {
  const offset = date.getTimezoneOffset() * 60_000;
  return new Date(date.getTime() - offset).toISOString().slice(0, 16);
};

const todayDate = () => formatDateTimeLocal(new Date());

const tomorrowDate = () => {
  const date = new Date();
  date.setDate(date.getDate() + 1);
  return formatDateTimeLocal(date);
};

const emptyGuest: CheckInGuestDraft = {
  fullName: "",
  phone: "",
  email: "",
  idCardNumber: "",
  idCardType: "CCCD",
  nationality: "Vietnam",
  isPrimary: true,
};

const reservationPriority: Record<ReservationStatus, number> = {
  CANCELLATION_PENDING: 0,
  CHECKED_IN: 1,
  CONFIRMED: 2,
  PAYMENT_PENDING: 3,
  DRAFT: 4,
  NO_SHOW: 5,
  CHECKED_OUT: 6,
  CANCELLED: 7,
};

const ACTION_LABELS: Record<string, string> = {
  CONFIRM: "Xác nhận đặt phòng", CHECK_IN: "Nhận phòng", CHECK_OUT: "Trả phòng",
  GUEST_ADDED_DURING_STAY: "Thêm khách trong kỳ lưu trú",
  GUEST_MOVED_DURING_STAY: "Chuyển khách giữa các phòng",
  GUEST_PROFILE_UPDATED: "Cập nhật hồ sơ khách lưu trú",
  CANCEL: "Hủy đặt phòng", MARK_NO_SHOW: "Ghi nhận khách không đến",
  RESERVATION_CORRECTED: "Sửa thao tác đặt phòng",
  UPDATE_CHECKOUT_FEE: "Điều chỉnh phụ phí", REFUND: "Xử lý hoàn tiền",
  PAYMENT_RECEIVED: "Ghi nhận thanh toán", PAYMENT_SESSION_CREATED: "Tạo phiên thanh toán",
  ROOM_HOLD_RELEASED_MANUALLY: "Nhả giữ phòng thủ công",
  ROOM_HOLD_AUTO_EXPIRED: "Giữ phòng tự hết hạn",
  RESERVATION_AUTO_CANCELLED: "Hệ thống tự hủy reservation",
  CHECKOUT_RECONCILIATION_REQUESTED: "Yêu cầu quản lý đối soát",
  CHECKOUT_RECONCILIATION_PASSED: "Đối soát checkout khớp",
  CHECKOUT_RECONCILIATION_OVERRIDDEN: "Quản lý duyệt điều chỉnh đối soát",
  PAYMENT_MARKED_PAID_MANUALLY: "Quản lý khôi phục giao dịch từ sự kiện SePay",
  PROVIDER_EVENT_REVIEW_REQUIRED: "Event SePay cần đối soát",
  PRICE_OVERRIDDEN: "Điều chỉnh giá walk-in",
  PASSWORD_RESET_BY_ADMIN: "ADMIN đặt lại mật khẩu",
};

function RefundChannelSelector({
  value,
  onChange,
  localize,
}: {
  value: "MANUAL_BANK_TRANSFER" | "CASH_AT_COUNTER";
  onChange: (value: "MANUAL_BANK_TRANSFER" | "CASH_AT_COUNTER") => void;
  localize: (vi: string, en: string) => string;
}) {
  return (
    <fieldset>
      <legend className="text-sm font-semibold text-[#0F2A43]">{localize("Chọn kênh hoàn tiền", "Choose refund channel")}</legend>
      <div className="mt-3 grid gap-3 sm:grid-cols-2">
        <label className={`cursor-pointer rounded-xl border p-4 transition ${value === "CASH_AT_COUNTER" ? "border-emerald-500 bg-emerald-50 ring-1 ring-emerald-500/30" : "border-[#0F2A43]/10 bg-white"}`}>
          <input type="radio" name="refundChannel" checked={value === "CASH_AT_COUNTER"} onChange={() => onChange("CASH_AT_COUNTER")} className="sr-only" />
          <span className="block text-sm font-bold text-emerald-900">{localize("Tiền mặt tại quầy", "Cash at counter")}</span>
          <span className="mt-1 block text-xs leading-5 text-[#66727C]">{localize("Tạo khoản hoàn chờ xử lý; chỉ hoàn tất sau khi staff xác nhận đã giao tiền trực tiếp.", "Create a pending refund; complete it only after staff confirms the cash handover.")}</span>
        </label>
        <label className={`cursor-pointer rounded-xl border p-4 transition ${value === "MANUAL_BANK_TRANSFER" ? "border-sky-500 bg-sky-50 ring-1 ring-sky-500/30" : "border-[#0F2A43]/10 bg-white"}`}>
          <input type="radio" name="refundChannel" checked={value === "MANUAL_BANK_TRANSFER"} onChange={() => onChange("MANUAL_BANK_TRANSFER")} className="sr-only" />
          <span className="block text-sm font-bold text-sky-900">QR</span>
          <span className="mt-1 block text-xs leading-5 text-[#66727C]">{localize("Dùng tài khoản khách đã cung cấp, quét QR và chờ ngân hàng xác nhận tự động.", "Use the customer's saved bank account, scan the QR code, and wait for automatic bank confirmation.")}</span>
        </label>
      </div>
    </fieldset>
  );
}

function AssignedRoomDisplay({
  groups,
  emptyLabel,
  singleTypeListed = false,
}: {
  groups: AssignedRoomGroup[];
  emptyLabel: string;
  singleTypeListed?: boolean;
}) {
  if (groups.length === 0) {
    return <span className="inline-flex rounded-lg border border-dashed border-[#0F2A43]/15 px-2.5 py-1.5 text-xs font-semibold text-[#66727C]">{emptyLabel}</span>;
  }

  return (
    <div className="space-y-2">
      {groups.map((group) => (
        <div key={group.key}>
          <p className={`whitespace-normal text-[10px] leading-4 [overflow-wrap:anywhere] font-bold uppercase tracking-[0.08em] text-[#66727C] ${singleTypeListed && group.key !== "ungrouped" ? "@min-[640px]/list:hidden" : ""}`} title={group.label}>{group.label}</p>
          <div className="mt-1 flex flex-wrap gap-1.5">
            {group.roomNames.map((roomName) => (
              <span key={roomName} className="inline-flex min-h-7 items-center rounded-lg border border-emerald-200 bg-emerald-50 px-2.5 font-mono text-xs font-bold text-emerald-800">
                #{roomName}
              </span>
            ))}
          </div>
        </div>
      ))}
    </div>
  );
}

function RefundBookingActions({ bookingId, booking, children }: {
  bookingId: number;
  booking?: ReservationItem;
  children: (reservation: ReservationItem) => React.ReactNode;
}) {
  const { localize } = useLanguage();
  const [fetched, setFetched] = useState<ReservationItem | "error" | null>(null);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    if (booking) return;
    const controller = new AbortController();
    void apiClient.get(`/api/reservations/${bookingId}`, { signal: controller.signal }).then(response => {
      const result = toData<ReservationItem>(response);
      if (!controller.signal.aborted) setFetched(result?.id === bookingId ? result : "error");
    }).catch(() => {
      if (!controller.signal.aborted) setFetched("error");
    });
    return () => controller.abort();
  }, [attempt, booking, bookingId]);

  const record = booking ?? fetched;
  if (record === "error") return (
    <div role="status" className="flex flex-wrap items-center justify-between gap-2 text-sm text-amber-900">
      {localize("Chưa tải được thông tin đơn.", "Could not load this reservation.")}
      <button type="button" className="min-h-11 px-2 font-bold underline" onClick={() => {
        setFetched(null);
        setAttempt(value => value + 1);
      }}>{localize("Thử lại", "Retry")}</button>
    </div>
  );
  if (!record) return <p role="status" className="text-sm text-[#66727C]">{localize("Đang tải thông tin đơn…", "Loading reservation…")}</p>;
  return children(record);
}

export default function ReservationsManagement() {
  const router = useRouter();
  const { locale, localeTag, localize } = useLanguage();
  const { isAdmin, isStaff, operatorScope } = useDashboardRole();
  const [reservations, setReservations] = useState<ReservationItem[]>([]);
  const [availableRooms, setAvailableRooms] = useState<RoomItem[]>([]);
  const [selectedReservation, setSelectedReservation] = useState<ReservationItem | null>(null);
  const [tender, setTender] = useState<Tender | null>(null);
  const tenderBusy = useRef(false);
  const [finalPayment, setFinalPayment] = useState<FinalPayment | null>(null);
  const [isChargeBreakdownOpen, setIsChargeBreakdownOpen] = useState(false);
  const [cashierShiftRequired, setCashierShiftRequired] = useState(false);
  const [cashNotice, setCashNotice] = useState<{ message: string; success?: boolean } | null>(null);
  const [checkInDrafts, setCheckInDrafts] = useState<CheckInRoomDraft[]>([]);
  const checkInRequest = useRef(0);
  const [checkInFeedback, setCheckInFeedback] = useState("");
  const [checkInGuard, setCheckInGuard] = useState<"ready" | "refresh" | "unknown" | "blocked">("ready");
  const [searchQuery, setSearchQuery] = useState("");
  const [linkedReservationCode, setLinkedReservationCode] = useState("");
  const [serviceQueueOnly, setServiceQueueOnly] = useState(false);
  const [selectedStatus, setSelectedStatus] = useState<"ALL" | ReservationStatus>("ALL");
  const [recoveryTarget, setRecoveryTarget] = useState<ReservationItem | null>(null);
  const [operationsFilter, setOperationsFilter] = useState("ALL");
  const [operations, setOperations] = useState<{ pending: number[]; history: number[]; contact: number[] }>({ pending: [], history: [], contact: [] });
  const [paymentFilter, setPaymentFilter] = useState<PaymentFilter>("ALL");
  const [stayDate, setStayDate] = useState("");
  const [timeScope, setTimeScope] = useState<DashboardTimeScope>("ALL");
  const [timeGrouping, setTimeGrouping] = useState<DashboardTimeGrouping>("DAY");
  const [isLoading, setIsLoading] = useState(true);
  const [actionLoading, setIsActionLoading] = useState(false);
  const [invoiceRequest, setInvoiceRequest] = useState<{ id: number; trigger: HTMLButtonElement } | null>(null);
  const isActionLoading = actionLoading || invoiceRequest !== null;
  const [toast, setToast] = useState<{ message: string; type: "success" | "error" | "info" } | null>(null);
  const [pendingFinalPaymentId, setPendingFinalPaymentId] = useState<number | null>(null);
  const [isWalkInOpen, setIsWalkInOpen] = useState(false);
  const [walkInRooms, setWalkInRooms] = useState<RoomItem[]>([]);
  const [selectedWalkInRoomIds, setSelectedWalkInRoomIds] = useState<number[]>([]);
  const [walkInGuestsByRoom, setWalkInGuestsByRoom] = useState<Record<number, CheckInGuestDraft[]>>({});
  const [walkInPriceOverrides, setWalkInPriceOverrides] = useState<Record<number, WalkInPriceOverrideDraft>>({});
  const [walkInNow, setWalkInNow] = useState(new Date());
  const [walkInPayer, setWalkInPayer] = useState<CheckInGuestDraft | "visitor" | null>(null);
  const [visitorPayer, setVisitorPayer] = useState("");
  const [walkInPaymentMethod, setWalkInPaymentMethod] = useState<"NONE" | "CASH" | "SEPAY">("NONE");
  const [walkInAddOnCatalog, setWalkInAddOnCatalog] = useState<AddOnServiceItem[]>([]);
  const [walkInAddOnSelections, setWalkInAddOnSelections] = useState<Record<number, AddOnSelection>>({});
  const [isWalkInAddOnLoading, setIsWalkInAddOnLoading] = useState(false);
  const [walkInAddOnError, setWalkInAddOnError] = useState("");
  const [isRefundFeeOpen, setIsRefundFeeOpen] = useState(false);

  const [refundAdditionalFee, setRefundAdditionalFee] = useState("0");
  const [refundFeeReasonCode, setRefundFeeReasonCode] = useState("LATE_SERVICE_CHARGE");
  const [refundFeeReason, setRefundFeeReason] = useState("");
  const [refundFeeError, setRefundFeeError] = useState("");
  const [isCheckoutEscalationOpen, setIsCheckoutEscalationOpen] = useState(false);
  const [checkoutEscalationForm, setCheckoutEscalationForm] = useState({
    reasonCode: "PROVIDER_EVENT_UNMATCHED",
    note: "",
  });
  const [checkoutEscalationError, setCheckoutEscalationError] = useState("");
  const [pendingRefunds, setPendingRefunds] = useState<PendingRefund[]>([]);
  const [refundQueueLoadFailed, setRefundQueueLoadFailed] = useState(false);
  useEffect(() => {
    const id = new URLSearchParams(location.search).get("refund");
    if (!id || !pendingRefunds.some(r => r.refundId === id)) return;
    const card = document.querySelector<HTMLElement>('[data-refund-id="' + CSS.escape(id) + '"]');
    if (card) {
      card.tabIndex = -1;
      card.focus();
      card.scrollIntoView({block:"center"});
      history.replaceState(history.state, "", location.pathname);
    }
  }, [pendingRefunds]);
  const reservationsRequest = useRef(0);
  const viewedFromQr = useRef<{ request: number; item: ReservationItem } | null>(null);
  const refundQueueRequest = useRef(0);
  const [expandedRefundId, setExpandedRefundId] = useState<string | null>(null);
  const [refundReservationTarget, setRefundReservationTarget] = useState<ReservationItem | null>(null);
  const [sePayRecoveryCandidates, setSePayRecoveryCandidates] = useState<SePayRecoveryCandidate[]>([]);
  const [isRecoveryCandidatesLoading, setIsRecoveryCandidatesLoading] = useState(false);
  const [sePayActionTarget, setSePayActionTarget] = useState<{ event: SePayReviewEvent; kind: SePayActionKind } | null>(null);
  const [sePayActionForm, setSePayActionForm] = useState({
    paymentTransactionId: "",
    providerOccurredAtUtc: "",
    note: "",
    reason: "",
    reasonCode: "PROVIDER_EVENT_RECOVERY",
    evidenceReference: "",
    refundChannel: "MANUAL_BANK_TRANSFER" as "MANUAL_BANK_TRANSFER" | "CASH_AT_COUNTER",
  });
  const [sePayActionError, setSePayActionError] = useState("");
  const [reviewBlocked, setReviewBlocked] = useState(false);
  const cashPointerGuard = useRef(0);
  const [confirmAction, setConfirmAction] = useState<ConfirmAction | null>(null);
  const [stayAction, setStayAction] = useState<{ stay: ReservationItem; mode: "extend" | "reject" } | null>(null);
  const [cancelTarget, setCancelTarget] = useState<ReservationItem | null>(null);
  const [cancelReason, setCancelReason] = useState("");
  const [cancellationPenaltyAmount, setCancellationPenaltyAmount] = useState("0");
  const [cancellationPenaltyReasonCode, setCancellationPenaltyReasonCode] = useState("NO_PENALTY");
  const [cancellationPenaltyNote, setCancellationPenaltyNote] = useState("");
  const [cancellationPenaltyError, setCancellationPenaltyError] = useState("");
  const [roomHoldReleaseTarget, setRoomHoldReleaseTarget] = useState<ReservationItem | null>(null);
  const [roomHoldReleaseReasonCode, setRoomHoldReleaseReasonCode] = useState("CUSTOMER_ABANDONED_PAYMENT");
  const [roomHoldReleaseNote, setRoomHoldReleaseNote] = useState("");
  const [roomHoldReleaseError, setRoomHoldReleaseError] = useState("");
  const [refundMethodTarget, setRefundMethodTarget] = useState<{
    reservation: ReservationItem;
    context: RefundMethodContext;
    quote?: { expectedRefundAmount: number; paymentRevision: string; reservationVersion: number };
  } | null>(null);
  const [refundChannel, setRefundChannel] = useState<"MANUAL_BANK_TRANSFER" | "CASH_AT_COUNTER">("MANUAL_BANK_TRANSFER");
  const [consentFor, confirmChannel] = useState<string | null>(null);
  const channelChange = refundMethodTarget?.context === "CHECKOUT" && finalPayment?.uncoveredRefundAmount
    && finalPayment.previousRefundChannels?.some(previous => previous !== refundChannel)
    ? [refundMethodTarget.reservation.id, refundMethodTarget.quote?.paymentRevision, refundChannel].join("/") : null;
  const [manualRefundTarget, setManualRefundTarget] = useState<ManualRefundTarget | null>(null);
  const [manualRefundDetails, setManualRefundDetails] = useState<ManualRefundDetails | null>(null);
  const [recipientDraft,setRecipientDraft] = useState<{operator: typeof operatorScope; data:RecipientDraft | null} | null>(null);
  const recipientCheck = manualRefundDetails?.cancellationReceipt && cancellationCheck(manualRefundDetails,
    recipientDraft?.operator === operatorScope ? recipientDraft?.data ?? null : null,isAdmin,true);
  const qrOpening = useRef(false);
  const [payoutConfig, setPayoutConfig] = useState<PayoutConfig | null>(null);
  const [isManualDetailsLoading, setIsManualDetailsLoading] = useState(false);
  const bankScreen = useRef<string | null>(null);
  const qrPage = () => bankScreen.current ??= crypto.randomUUID();
  const [qrInterrupted, interruptQr] = useState(false);
  useEffect(() => {
    if (!manualRefundDetails?.refundQrCodeUrl) return;
    const pauseQr = () => interruptQr(true);
    const hide = () => { if (document.hidden) pauseQr(); };
    window.addEventListener("offline", pauseQr);
    document.addEventListener("visibilitychange", hide);
    const end = manualRefundDetails.validUntil ? Date.parse(manualRefundDetails.validUntil) : Infinity;
    const timer = window.setInterval(() => {
      if (!navigator.onLine || Date.now() >= end) pauseQr();
    }, 250);
    return () => {
      window.removeEventListener("offline", pauseQr);
      document.removeEventListener("visibilitychange", hide);
      window.clearInterval(timer);
    };
  }, [manualRefundDetails?.refundQrCodeUrl, manualRefundDetails?.validUntil]);
  const manualOpenSequence = useRef(0);
  const [manualTransferredAt, setManualTransferredAt] = useState("");
  const [transferState, setTransferState] = useState<"" | "NOT_SENT" | "SENT_OR_UNKNOWN">("");
  const [confirmedProofId, setConfirmedProofId] = useState<number | null>(null);
  const [manualTransferError, setManualTransferError] = useState("");
  const manualTransferProof = manualRefundDetails ? attachedReceipt(manualRefundDetails) : null;
  const currentReceiptUrl = useReceiptUrl(manualRefundDetails?.proofImageUrl);
  const manualTransferConfirmed = confirmedProofId != null && confirmedProofId === manualTransferProof?.assetId;
  const [manualFallbackReason, setManualFallbackReason] = useState("");
  const [receiptChangeReason, setReceiptChangeReason] = useState("");
  const [isManualProofUploading, setIsManualProofUploading] = useState(false);
  const [manualQrFailed, setManualQrFailed] = useState(false);
  const [invoicePreview, setInvoicePreview] = useState<{ invoice: ReservationInvoice; trigger: HTMLButtonElement } | null>(null);
  const failedInvoiceTrigger = useRef<HTMLButtonElement | null>(null);
  const [departureTarget, setDepartureTarget] = useState<ReservationItem | null>(null);
  const [stayStart,setStayStart] = useState<{slot:number; purpose?:number; depart?:"GROUP"|"SEPARATE"}>();
  const [serviceReservationTarget, setServiceReservationTarget] = useState<ReservationItem | null>(null);
  const [reservationAuditTarget, setReservationAuditTarget] = useState<ReservationItem | null>(null);
  const [reservationAuditLogs, setReservationAuditLogs] = useState<ReservationAuditItem[]>([]);
  const [reservationAuditError, setReservationAuditError] = useState("");
  const [isReservationAuditLoading, setIsReservationAuditLoading] = useState(false);

  const showToast = useCallback((message: string, type: "success" | "error" | "info" = "info") => {
    setToast({ message, type });
  }, []);

  const [walkInForm, setWalkInForm] = useState({
    customerProfileId: "",
    customerName: "",
    customerPhone: "",
    customerEmail: "",
    customerIdCard: "",
    customerIdCardType: "CCCD" as CheckInGuestDraft["idCardType"],
    guestCount: "1",
    checkIn: "",
    checkOut: "",
    note: "Walk-in booking",
  });
  const [walkInErrors, setWalkInErrors] = useState<Record<string, string>>({});

  const walkInErrorMessages = useMemo(
    () => Array.from(new Set(Object.values(walkInErrors).filter(Boolean))),
    [walkInErrors],
  );
  // No guest id exists until check-in. A changed draft must be selected again.
  const payerChoices = walkInRooms.filter(room => selectedWalkInRoomIds.includes(room.id))
    .flatMap(room => (walkInGuestsByRoom[room.id] ?? []).map((guest, index) => ({guest, label:
      "#" + room.roomName + " · " + (index + 1) + " · " + guest.fullName.trim()})))
    .filter(option => option.guest.fullName.trim());
  const payerChoice = payerChoices.find(option => option.guest === walkInPayer);
  const walkInEnteredGuestCount = Object.values(walkInGuestsByRoom)
    .reduce((total, guests) => total + guests.length, 0);
  const selectedWalkInGuestCapacity = calculateSelectedGuestCapacity(
    walkInRooms
      .filter((room) => selectedWalkInRoomIds.includes(room.id))
      .map((room) => ({ quantity: 1, maxGuestsPerRoom: room.maxGuestsPerRoom })),
  );
  const walkInGuestCount = Math.max(1, Number(walkInForm.guestCount) || 1);
  const walkInServiceNights = chargeableNights(
    formatDateTimeLocal(walkInNow),
    walkInForm.checkOut,
  );
  const walkInSelectedAddOns = walkInAddOnCatalog
    .filter((service) => Boolean(walkInAddOnSelections[service.id]))
    .map((service) => ({
      serviceId: service.id,
      quantity: walkInAddOnSelections[service.id].quantity,
      notes: walkInAddOnSelections[service.id].notes.trim() || undefined,
    }));
  const checkInEnteredGuestCount = checkInDrafts
    .reduce((total, draft) => total + draft.guests.length, 0);
  const checkInGuestCapacity = checkInDrafts
    .reduce((total, draft) => total + draft.maxGuestsPerRoom, 0);

  const clearWalkInError = (key: string) => {
    setWalkInErrors((current) => {
      if (!current[key] && !current.form) return current;
      const next = { ...current };
      delete next[key];
      delete next.form;
      return next;
    });
  };

  const selectedWalkInRoomTypes = useMemo(() => {
    const grouped = new Map<number, { roomTypeId: number; name: string; nameEn?: string; quantity: number }>();
    walkInRooms.filter((room) => selectedWalkInRoomIds.includes(room.id)).forEach((room) => {
      const current = grouped.get(room.roomTypeId);
      if (current) current.quantity += 1;
      else grouped.set(room.roomTypeId, {
        roomTypeId: room.roomTypeId,
        name: room.roomTypeName,
        nameEn: room.roomTypeNameEn,
        quantity: 1,
      });
    });
    return Array.from(grouped.values());
  }, [selectedWalkInRoomIds, walkInRooms]);

  const openWalkInModal = useCallback(async (preselectedRoomId?: number) => {
    const actualCheckIn = new Date();
    const defaultCheckOut = new Date(actualCheckIn);
    defaultCheckOut.setHours(defaultCheckOut.getHours() + 2);
    setIsWalkInOpen(true);
    setWalkInNow(actualCheckIn);
    setWalkInForm((current) => ({
      ...current,
      checkIn: formatDateTimeLocal(actualCheckIn),
      checkOut: formatDateTimeLocal(defaultCheckOut),
    }));
    setWalkInPayer(null);
    setVisitorPayer("");
    setWalkInPaymentMethod("NONE");
    setWalkInErrors({});
    setSelectedWalkInRoomIds([]);
    setWalkInGuestsByRoom({});
    setWalkInPriceOverrides({});
    setWalkInAddOnSelections({});
    setWalkInAddOnError("");
    setIsWalkInAddOnLoading(true);
    try {
      const res = await apiClient.get("/api/rooms/search?status=AVAILABLE&cleaningStatus=CLEAN");
      const data = toData<RoomItem[]>(res);
      const cleanRooms = Array.isArray(data) ? data : [];
      setWalkInRooms(cleanRooms);

      if (preselectedRoomId) {
        const requestedRoom = cleanRooms.find((room) => room.id === preselectedRoomId);
        if (requestedRoom) {
          setSelectedWalkInRoomIds([requestedRoom.id]);
          setWalkInGuestsByRoom({
            [requestedRoom.id]: [{
              ...emptyGuest,
            }],
          });
        } else {
          showToast("Phòng đã chọn không còn ở trạng thái sẵn sàng và sạch.", "error");
        }
      }
    } catch (error: unknown) {
      setWalkInRooms([]);
      showToast(getApiErrorMessage(error, "Không thể tải danh sách phòng trống sạch"), "error");
    }
    try {
      setWalkInAddOnCatalog(await getAddOnCatalog("BOOKING_TIME"));
    } catch (error: unknown) {
      setWalkInAddOnCatalog([]);
      setWalkInAddOnError(getApiErrorMessage(
        error,
        localize(
          "Không thể tải dịch vụ thêm. Vẫn có thể tạo walk-in chỉ với phòng.",
          "Could not load add-on services. You can still create the walk-in with rooms only.",
        ),
      ));
    } finally {
      setIsWalkInAddOnLoading(false);
    }
  }, [localize, showToast]);

  useEffect(() => {
    if (!isWalkInOpen) return;
    setWalkInNow(new Date());
    // datetime-local chỉ dùng độ chính xác đến phút; cập nhật mỗi 30 giây tránh
    // render lại toàn bộ màn hình reservation mỗi giây khi modal đang mở.
    const timer = window.setInterval(() => setWalkInNow(new Date()), 30_000);
    return () => window.clearInterval(timer);
  }, [isWalkInOpen]);

  const firstSelectedWalkInRoomId = selectedWalkInRoomIds[0];

  useEffect(() => {
    if (!isWalkInOpen || !firstSelectedWalkInRoomId) return;

    setWalkInGuestsByRoom((current) => {
      const roomGuests = current[firstSelectedWalkInRoomId];
      if (!roomGuests?.length) return current;

      const selectedPrimaryIndex = roomGuests.findIndex((guest) => guest.isPrimary);
      const primaryIndex = selectedPrimaryIndex >= 0 ? selectedPrimaryIndex : 0;
      const primaryGuest = roomGuests[primaryIndex];
      const nextPrimaryGuest: CheckInGuestDraft = {
        ...primaryGuest,
        fullName: walkInForm.customerName,
        phone: walkInForm.customerPhone,
        email: walkInForm.customerEmail,
        idCardNumber: walkInForm.customerIdCard,
        idCardType: walkInForm.customerIdCardType,
        isPrimary: true,
      };

      if (primaryGuest.fullName === nextPrimaryGuest.fullName
        && primaryGuest.phone === nextPrimaryGuest.phone
        && primaryGuest.email === nextPrimaryGuest.email
        && primaryGuest.idCardNumber === nextPrimaryGuest.idCardNumber
        && primaryGuest.idCardType === nextPrimaryGuest.idCardType
        && primaryGuest.isPrimary) {
        return current;
      }

      return {
        ...current,
        [firstSelectedWalkInRoomId]: roomGuests.map((guest, index) => (
          index === primaryIndex ? nextPrimaryGuest : guest
        )),
      };
    });
  }, [
    firstSelectedWalkInRoomId,
    isWalkInOpen,
    walkInForm.customerEmail,
    walkInForm.customerIdCard,
    walkInForm.customerIdCardType,
    walkInForm.customerName,
    walkInForm.customerPhone,
  ]);

  const toggleWalkInRoom = (roomId: number) => {
    const selected = selectedWalkInRoomIds.includes(roomId);
    setSelectedWalkInRoomIds((current) => selected ? current.filter((id) => id !== roomId) : [...current, roomId]);
    setWalkInGuestsByRoom((current) => {
      if (selected) {
        const next = { ...current };
        delete next[roomId];
        return next;
      }
      const isFirstRoom = selectedWalkInRoomIds.length === 0;
      return {
        ...current,
        [roomId]: [{
          ...emptyGuest,
          fullName: isFirstRoom ? walkInForm.customerName : "",
          phone: isFirstRoom ? walkInForm.customerPhone : "",
          email: isFirstRoom ? walkInForm.customerEmail : "",
          idCardNumber: isFirstRoom ? walkInForm.customerIdCard : "",
          idCardType: isFirstRoom ? walkInForm.customerIdCardType : "CCCD",
        }],
      };
    });
  };

  const updateWalkInGuest = (roomId: number, guestIndex: number, patch: Partial<CheckInGuestDraft>) =>
    setWalkInGuestsByRoom((current) => ({
      ...current,
      [roomId]: (current[roomId] || []).map((guest, index) => index === guestIndex ? { ...guest, ...patch } : guest),
    }));

  const addWalkInGuest = (roomId: number) => {
    const room = walkInRooms.find((item) => item.id === roomId);
    const roomGuests = walkInGuestsByRoom[roomId] || [];
    const roomCapacity = normalizeGuestCapacity(room?.maxGuestsPerRoom);
    const totalEnteredGuests = Object.values(walkInGuestsByRoom)
      .reduce((total, guests) => total + guests.length, 0);
    const declaredGuestCount = Number(walkInForm.guestCount);
    if (roomGuests.length >= roomCapacity) {
      showToast(localize(
        `Phòng #${room?.roomName || roomId} chỉ chứa tối đa ${roomCapacity} khách.`,
        `Room #${room?.roomName || roomId} allows at most ${roomCapacity} guests.`,
      ), "error");
      return;
    }
    if (Number.isInteger(declaredGuestCount) && declaredGuestCount > 0
      && totalEnteredGuests >= declaredGuestCount) {
      showToast(localize(
        `Đơn chỉ khai báo tối đa ${declaredGuestCount} khách.`,
        `This reservation declares at most ${declaredGuestCount} guests.`,
      ), "error");
      return;
    }
    setWalkInGuestsByRoom((current) => ({
      ...current,
      [roomId]: [...(current[roomId] || []), { ...emptyGuest, isPrimary: false }],
    }));
  };

  const removeWalkInGuest = (roomId: number, guestIndex: number) => setWalkInGuestsByRoom((current) => ({
    ...current,
    [roomId]: (current[roomId] || []).filter((_, index) => index !== guestIndex),
  }));

  const closeReservationModal = () => {
    setTender(null);
    setStayStart(undefined);
    checkInRequest.current++;
    setIsActionLoading(false);
    setIsChargeBreakdownOpen(false);
    setSelectedReservation(null);
    setFinalPayment(null);
    setCashierShiftRequired(false);
    setCheckInDrafts([]);
    setAvailableRooms([]);
  };

  const loadReservations = useCallback(async (showLoading = false) => {
    const request = ++reservationsRequest.current;
    if (showLoading) setIsLoading(true);
    try {
      const res = await cachedGet("/api/reservations");
      if (request !== reservationsRequest.current) return;
      const data = toData<ReservationItem[]>(res);
      const rows = Array.isArray(data) ? data : [];
      // Keep the newer verified detail if this list was requested before View reservation.
      const viewed = viewedFromQr.current?.request === request ? viewedFromQr.current.item : null;
      setReservations(viewed ? [viewed, ...rows.filter(row => row.id !== viewed.id)] : rows);
      void apiClient.get("/api/reservation-operations/index").then(index => setOperations(index.data))
        .catch(() => showToast("Không tải được danh sách theo dõi hủy và khôi phục.", "error"));
    } catch (error: unknown) {
      if (request !== reservationsRequest.current) return;
      showToast(getApiErrorMessage(error, "Không thể tải danh sách reservation"), "error");
      if (viewedFromQr.current?.request !== request) setReservations([]);
    } finally {
      setIsLoading(false);
    }
  }, [showToast]);

  const loadPendingRefunds = useCallback(async () => {
    const request = ++refundQueueRequest.current;
    try {
      const response = await apiClient.get("/api/payments/refunds/pending");
      const refunds = toData<PendingRefund[]>(response);
      if (!Array.isArray(refunds)) throw new Error("Invalid refund queue response");
      if (request === refundQueueRequest.current) {
        setPendingRefunds(refunds);
        setRefundQueueLoadFailed(false);
      }
      return refunds;
    } catch (error) {
      if (request === refundQueueRequest.current) {
        const status = getApiErrorStatus(error);
        if (status === 401 || status === 403) setPendingRefunds([]);
        setRefundQueueLoadFailed(true);
      }
      return [];
    }
  }, []);

  const reviewQueue = useReviewQueue();
  const loadSePayReviewEvents = reviewQueue.reload;

  const loadSePayRecoveryCandidates = useCallback(async () => {
    if (!isAdmin) return;
    setIsRecoveryCandidatesLoading(true);
    try {
      const response = await apiClient.get("/api/payments/sepay/recovery-candidates");
      const data = toData<SePayRecoveryCandidate[]>(response);
      setSePayRecoveryCandidates(Array.isArray(data) ? data : []);
    } catch (error: unknown) {
      setSePayRecoveryCandidates([]);
      setSePayActionError(getApiErrorMessage(error, "Không thể tải danh sách giao dịch có thể khôi phục"));
    } finally {
      setIsRecoveryCandidatesLoading(false);
    }
  }, [isAdmin]);

  const openSePayAction = (event: SePayReviewEvent, kind: SePayActionKind) => {
    setReviewBlocked(false);
    setSePayActionTarget({ event, kind });
    setSePayActionForm({
      paymentTransactionId: "",
      providerOccurredAtUtc: "",
      note: "",
      reason: "",
      reasonCode: "PROVIDER_EVENT_RECOVERY",
      evidenceReference: "",
      refundChannel: "MANUAL_BANK_TRANSFER",
    });
    setSePayActionError("");
    if (kind === "RECOVER") void loadSePayRecoveryCandidates();
  };

  const closeSePayAction = () => {
    if (isActionLoading) return;
    setSePayActionTarget(null);
    setSePayActionError("");
  };

  const submitSePayAction = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!sePayActionTarget || reviewBlocked || isActionLoading) return;
    const { event: reviewEvent, kind } = sePayActionTarget;
    const paymentTransactionId = sePayActionForm.paymentTransactionId.trim();
    const reason = sePayActionForm.reason.trim();
    let providerOccurredAtUtc: string | undefined;

    if (kind === "MATCH") {
      if (!paymentTransactionId) {
        setSePayActionError(localize("Tìm và chọn đúng giao dịch cần ghép.", "Find and select the payment to match."));
        return;
      }
      if (!reviewEvent.providerOccurredAtUtc) {
        const parsed = new Date(sePayActionForm.providerOccurredAtUtc);
        if (!sePayActionForm.providerOccurredAtUtc || Number.isNaN(parsed.getTime())) {
          setSePayActionError(localize("Thời điểm ngân hàng không hợp lệ.", "Enter a valid bank time."));
          return;
        }
        providerOccurredAtUtc = parsed.toISOString();
      }
    } else if (kind === "RECOVER") {
      if (!paymentTransactionId) {
        setSePayActionError("Vui lòng chọn giao dịch cần khôi phục.");
        return;
      }
      if (!sePayActionForm.reasonCode.trim() || !sePayActionForm.note.trim()) {
        setSePayActionError("Mã lý do và ghi chú đối soát là bắt buộc.");
        return;
      }
    } else if (!reason) {
      setSePayActionError(kind === "IGNORE" ? "Vui lòng nhập lý do bỏ qua." : "Vui lòng nhập lý do tạo hoàn tiền.");
      return;
    }

    const action = kind.toLowerCase();
    const scope = `sepay-review:${reviewEvent.eventId}:${action}`;
    setIsActionLoading(true);
    setSePayActionError("");
    try {
      if (kind === "MATCH") {
        await apiClient.patch(`/api/payments/sepay/events/${reviewEvent.eventId}/match`, {
          paymentTransactionId,
          providerOccurredAtUtc,
          note: sePayActionForm.note.trim() || undefined,
        }, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
        showToast(localize("Đã ghép giao dịch SePay.", "SePay transaction matched."), "success");
        await Promise.all([loadSePayReviewEvents(), loadReservations(), loadPendingRefunds()]);
      } else if (kind === "RECOVER") {
        await apiClient.patch(`/api/payments/sepay/events/${reviewEvent.eventId}/manual-reconcile`, {
          paymentTransactionId,
          reasonCode: sePayActionForm.reasonCode.trim(),
          note: sePayActionForm.note.trim(),
          ...(sePayActionForm.evidenceReference.trim()
            ? { evidenceReference: sePayActionForm.evidenceReference.trim() }
            : {}),
        }, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
        showToast(localize("Đã khôi phục giao dịch từ sự kiện SePay gốc.", "Payment restored from the original SePay event."), "success");
        await Promise.all([loadSePayReviewEvents(), loadReservations(), loadPendingRefunds()]);
      } else if (kind === "IGNORE") {
        await apiClient.patch(`/api/payments/sepay/events/${reviewEvent.eventId}/ignore`, { reason }, {
          headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) },
        });
        showToast("Đã lưu quyết định bỏ qua và audit", "success");
        await loadSePayReviewEvents();
      } else {
        await apiClient.post(`/api/payments/sepay/events/${reviewEvent.eventId}/refund`, {
          refundChannel: sePayActionForm.refundChannel,
          reason,
        }, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
        showToast("Đã tạo nghĩa vụ hoàn tiền từ giao dịch chưa ghép", "success");
        await Promise.all([loadSePayReviewEvents(), loadPendingRefunds()]);
      }
      clearIdempotencyKey(scope);
      setSePayActionTarget(null);
    } catch (error: unknown) {
      const status = getApiErrorStatus(error);
      const obsolete = status === 404 || /không còn ở trạng thái REVIEW_REQUIRED/i.test(getApiErrorMessage(error, ""));
      const denied = status === 401 || status === 403 || getApiErrorCode(error) === 5086;
      if (!status || status === 408 || status >= 500 || obsolete || denied) {
        setReviewBlocked(true);
        setSePayActionError(denied
          ? localize("Không còn quyền xử lý. Hãy kiểm tra tài khoản.", "You no longer have access. Check your account.")
          : obsolete ? localize("Sự kiện không còn chờ xử lý. Đóng cửa sổ và kiểm tra lịch sử.", "The event is no longer pending. Close and check the history.")
            : localize("Chưa rõ kết quả. Đóng cửa sổ và kiểm tra lịch sử giao dịch trước khi tiếp tục. Đừng gửi lại.", "Result unknown. Close and review the transaction history. Do not resubmit."));
        await loadSePayReviewEvents();
      } else {
        setSePayActionError(getApiErrorMessage(error, localize("Không thể xử lý giao dịch này.", "Could not process this transaction.")));
      }
    } finally {
      setIsActionLoading(false);
    }
  };

  useEffect(() => {
    void loadReservations(true);
    loadPendingRefunds();
    loadSePayReviewEvents();
    const params = new URLSearchParams(window.location.search);
    const folioId = Number(params.get("roomFolioId"));
    if (Number.isSafeInteger(folioId) && folioId > 0) {
      void apiClient.get(`/api/reservations/${folioId}`).then(response => {
        const reservation = toData<ReservationItem>(response);
        if (reservation.status === "CHECKED_IN") {
          const saved = browserSession.getItem("stay_return:"+folioId);
          const physical = Number(params.get("roomId"));
          const target = reservation.rooms?.find(r=>r.roomId===physical && r.status==="CHECKED_IN");
          if (saved || physical) {
            browserSession.removeItem("stay_return:"+folioId);
            const back = physical ? { slot:target?.id ?? -1 } : JSON.parse(saved || "{}");
            setStayStart(back);
            setPendingFinalPaymentId(folioId);
          } else setDepartureTarget(reservation);
        }
        window.history.replaceState(null, "", "/dashboard/reservations");
      }).catch(error => showToast(getApiErrorMessage(error, "Không mở được phiếu phòng"), "error"));
    }
    const finalPaymentId = Number(params.get("finalPaymentId"));
    if (Number.isFinite(finalPaymentId) && finalPaymentId > 0) {
      setPendingFinalPaymentId(finalPaymentId);
    }
    const reservationCode = params.get("reservationCode")?.trim();
    const legacyReservationId = params.get("reservationId")?.trim();
    if (reservationCode) {
      setLinkedReservationCode(reservationCode);
      setSearchQuery(reservationCode);
    } else if (legacyReservationId) {
      setSearchQuery(legacyReservationId);
    }
    setServiceQueueOnly(params.get("serviceQueue") === "1");
    const walkInRoomId = Number(params.get("walkInRoomId"));
    if (Number.isFinite(walkInRoomId) && walkInRoomId > 0) {
      void openWalkInModal(walkInRoomId);
      params.delete("walkInRoomId");
      const nextQuery = params.toString();
      window.history.replaceState(null, "", `${window.location.pathname}${nextQuery ? `?${nextQuery}` : ""}`);
    }
    const reloadOperationalData = () => {
      void loadReservations();
      void loadPendingRefunds();
      void loadSePayReviewEvents();
    };
    window.addEventListener("focus", reloadOperationalData);
    return () => window.removeEventListener("focus", reloadOperationalData);
  }, [loadPendingRefunds, loadReservations, loadSePayReviewEvents, openWalkInModal, showToast]);

  const pendingRefundsByReservation = useMemo(() => {
    const grouped = new Map<number, PendingRefund[]>();
    pendingRefunds.forEach((refund) => {
      if (refund.bookingId != null) grouped.set(refund.bookingId, [...(grouped.get(refund.bookingId) || []), refund]);
    });
    return grouped;
  }, [pendingRefunds]);

  const filteredReservations = useMemo(() => {
    const matchesText = createSearchMatcher(searchQuery);
    const selectedDayStart = stayDate ? new Date(`${stayDate}T00:00:00`).getTime() : null;
    const selectedDayEnd = selectedDayStart === null ? null : new Date(`${stayDate}T00:00:00`).setDate(new Date(`${stayDate}T00:00:00`).getDate() + 1);
    const matched = reservations.filter((reservation) => {
      const matchesStatus = selectedStatus === "ALL" || reservation.status === selectedStatus;
      const total = Number(
        reservation.projectedTotalAmount
          ?? reservation.actualTotalAmount
          ?? reservation.totalAmount
          ?? 0,
      );
      const paid = Number(reservation.paidAmount ?? 0);
      const matchesPayment = paymentFilter === "ALL"
        || (paymentFilter === "UNPAID" && paid <= 0)
        || (paymentFilter === "PARTIAL" && paid > 0 && paid < total)
        || (paymentFilter === "PAID" && paid >= total);
      const checkInTime = new Date(reservation.checkIn).getTime();
      const checkOutTime = new Date(reservation.checkOut).getTime();
      const matchesStayDate = selectedDayStart === null || selectedDayEnd === null
        || (checkInTime < selectedDayEnd && checkOutTime > selectedDayStart);
      const matchesTimeScope = matchesIntervalTimeScope(reservation.checkIn, reservation.checkOut, timeScope);
      const matchesSearch = matchesText(
        reservation.reservationCode, reservation.customerName, reservation.id,
        ...(reservation.rooms || []).map((room) => room.roomName),
      );
      const matchesLinkedReservation = !linkedReservationCode
        || reservation.reservationCode?.toLowerCase() === linkedReservationCode.toLowerCase();
      const hasPendingOperationalService = isOperationalServiceQueueReservation(
        reservation.status,
        reservation.services,
      );
      const matchesServiceQueue = !serviceQueueOnly || hasPendingOperationalService;
      if (operationsFilter === "RESTORE" && !operations.pending.includes(reservation.id)) return false;
      if (operationsFilter === "CONTACT" && !operations.contact.includes(reservation.id)) return false;
      if (operationsFilter === "LEGACY" && !reservation.cancellationRefundPending) return false;
      if (operationsFilter === "PAUSED" && !reservation.refunds?.some(r => r.recipientContactPaused)) return false;
      if (operationsFilter === "WAITING" && !reservation.refunds?.some(r =>
        r.status === "AWAITING_CUSTOMER_INFO" && !r.recipientContactPaused && !r.payoutReconciliationRequired)) return false;
      if (operationsFilter === "READY" && !reservation.refunds?.some(r => r.status === "REQUESTED")) return false;
      return matchesStatus && matchesPayment && matchesStayDate && matchesTimeScope && matchesSearch && matchesLinkedReservation && matchesServiceQueue;
    });
    return [...matched].sort((left, right) => {
      const refundPriority = Number(pendingRefundsByReservation.has(right.id)) - Number(pendingRefundsByReservation.has(left.id));
      if (refundPriority !== 0) return refundPriority;
      if (selectedStatus !== "ALL") {
        return new Date(left.checkIn).getTime() - new Date(right.checkIn).getTime();
      }

      const priorityDifference = reservationPriority[left.status] - reservationPriority[right.status];
      if (priorityDifference !== 0) return priorityDifference;

      const leftTime = new Date(
        left.status === "CHECKED_OUT" || left.status === "CANCELLED"
          ? left.actualCheckOut || left.checkOut
          : left.status === "CHECKED_IN"
            ? left.checkOut
            : left.checkIn,
      ).getTime();
      const rightTime = new Date(
        right.status === "CHECKED_OUT" || right.status === "CANCELLED"
          ? right.actualCheckOut || right.checkOut
          : right.status === "CHECKED_IN"
            ? right.checkOut
            : right.checkIn,
      ).getTime();

      if (left.status === "CHECKED_OUT" || left.status === "CANCELLED") {
        return rightTime - leftTime;
      }
      return leftTime - rightTime;
    });
  }, [operationsFilter, operations, linkedReservationCode, paymentFilter, pendingRefundsByReservation, reservations, searchQuery, selectedStatus, serviceQueueOnly, stayDate, timeScope]);

  const timeGroupedReservations = useMemo(
    () => groupByCalendarTime(filteredReservations, (reservation) => reservation.checkIn, timeGrouping),
    [filteredReservations, timeGrouping],
  );

  const timeGroupLabel = (group: (typeof timeGroupedReservations)[number]) => formatDashboardTimeGroupLabel(
    group,
    timeGrouping,
    localeTag,
    localize("Tuần", "Week"),
    localize("Chưa xác định ngày nhận phòng", "Unknown arrival date"),
  );

  const stats = useMemo(() => {
    return {
      total: reservations.length,
      draft: reservations.filter((item) => item.status === "DRAFT").length,
      confirmed: reservations.filter((item) => item.status === "CONFIRMED").length,
      checkedIn: reservations.filter((item) => item.status === "CHECKED_IN").length,
    };
  }, [reservations]);

  const openCheckIn = async (reservation: ReservationItem) => {
    const revision = ++checkInRequest.current;
    setCheckInFeedback("");
    setCheckInGuard("ready");
    setCheckInDrafts([]);
    setSelectedReservation(reservation);
    setFinalPayment(null);
    setIsActionLoading(true);
    try {
      const [detailRes, roomsRes] = await Promise.all([
        apiClient.get(`/api/reservations/${reservation.id}`),
        apiClient.get(`/api/rooms/available-for-reservation?reservationId=${reservation.id}`),
      ]);
      const detail = toData<ReservationItem>(detailRes);
      const rooms = toData<RoomItem[]>(roomsRes);
      if (revision !== checkInRequest.current) return;
      if (detail?.id !== reservation.id || detail.status !== "CONFIRMED" || !Array.isArray(rooms)) {
        showToast(localize("Đơn chưa sẵn sàng nhận phòng. Kiểm tra trạng thái đơn.", "Booking unavailable for check-in. Check its status."), "error");
        return;
      }
      setSelectedReservation(detail);
      setAvailableRooms(rooms);

      const drafts: CheckInRoomDraft[] = [];
      (detail.roomTypes || []).forEach((roomType) => {
        const quantity = Math.max(1, Number(roomType.quantity || 1));
        const slots = (detail.rooms || []).filter(slot => slot.reservationRoomTypeId === roomType.id).sort((a, b) => a.id - b.id);
        for (let index = 0; index < quantity; index += 1) {
          const assigned = slots[index];
          drafts.push({
            key: `${roomType.roomTypeId}-${index}`,
            reservationRoomId: assigned?.id,
            roomTypeId: roomType.roomTypeId,
            roomTypeName: roomType.roomTypeName,
            roomTypeNameEn: roomType.roomTypeNameEn,
            includedGuestsPerRoom: Math.max(1, Number(roomType.includedGuestsPerRoom || roomType.maxGuestsPerRoom || 1)),
            maxGuestsPerRoom: normalizeGuestCapacity(roomType.maxGuestsPerRoom),
            extraGuestPricePerCycle: Math.max(0, Number(roomType.extraGuestPricePerCycle || 0)),
            roomId: assigned?.roomId && rooms?.some(r => r.id === assigned.roomId && r.status === "AVAILABLE" && r.cleaningStatus === "CLEAN") ? String(assigned.roomId) : "",
            guests: [{ ...emptyGuest, fullName: index === 0 ? detail.customerName || "" : "" }],
          });
        }
      });
      setCheckInDrafts(drafts);
    } catch (error: unknown) {
      if (revision === checkInRequest.current) showToast(getApiErrorMessage(error, localize("Chưa tải được phòng trống. Hãy mở lại đơn.", "Could not load available rooms. Reopen the booking.")), "error");
    } finally {
      if (revision === checkInRequest.current) setIsActionLoading(false);
    }
  };

  const updateDraft = (key: string, patch: Partial<CheckInRoomDraft>) => {
    setCheckInDrafts((prev) => prev.map((item) => (item.key === key ? { ...item, ...patch } : item)));
  };

  const refreshCheckInChoices = async (reason = checkInGuard) => {
    if (!selectedReservation || reason === "blocked") return;
    const revision = ++checkInRequest.current;
    const id = selectedReservation.id;
    setIsActionLoading(true);
    setCheckInGuard(reason === "unknown" ? "unknown" : "refresh");
    setCheckInFeedback(localize("Đang kiểm tra đơn và phòng trống…", "Checking booking and availability…"));
    try {
      const detail = toData<ReservationItem>(await apiClient.get(`/api/reservations/${id}`));
      if (revision !== checkInRequest.current) return;
      if (detail?.id !== id) throw new Error("Unexpected booking");
      const slots = detail.rooms || [];
      if (detail.status !== "CONFIRMED" || detail.cancellationRefundPending || reason === "unknown"
          || detail.roomTypes?.reduce((count, line) => count + (line.quantity || 1), 0) !== checkInDrafts.length
          || checkInDrafts.some(row => !detail.roomTypes?.some(line => line.roomTypeId === row.roomTypeId))
          || checkInDrafts.some(row => row.reservationRoomId && !slots.some(slot => slot.id === row.reservationRoomId))
          || detail.checkIn !== selectedReservation.checkIn || detail.checkOut !== selectedReservation.checkOut) {
        setCheckInGuard("blocked");
        setAvailableRooms([]);
        setCheckInFeedback(detail.status === "CHECKED_IN"
          ? localize("Đơn đã nhận phòng. Kiểm tra các căn trong đơn, không gửi lại.", "Already checked in. Review the rooms and do not resubmit.")
          : localize("Hãy đóng và kiểm tra trạng thái, lịch sử đơn trước khi tiếp tục. Không gửi lại lúc này.", "Close and check the booking and history before continuing. Do not resubmit now."));
        void loadReservations();
        return;
      }
      const res = await apiClient.get("/api/rooms/available-for-reservation", { params: { reservationId: id } });
      if (revision !== checkInRequest.current) return;
      const rooms = toData<RoomItem[]>(res);
      if (!Array.isArray(rooms)) throw new Error("Invalid room list");
      const valid = (draft: CheckInRoomDraft) => rooms.some(room => room.id === Number(draft.roomId)
        && room.roomTypeId === draft.roomTypeId && room.status === "AVAILABLE" && room.cleaningStatus === "CLEAN");
      const choices = reason === "ready" ? suggestReadyRooms(checkInDrafts, rooms)
        : checkInDrafts.map(row => valid(row) ? row : { ...row, roomId: "" });
      setAvailableRooms(rooms);
      setCheckInDrafts(current => current.map((row, index) => ({ ...row, roomId: choices[index].roomId })));
      setCheckInGuard("ready");
      setCheckInFeedback(choices.every(row => row.roomId)
        ? localize("Đã cập nhật phòng trống. Kiểm tra lại từng căn trước khi nhận phòng.", "Availability updated. Review each room before check-in.")
        : suggestReadyRooms(choices, rooms).some(row => !row.roomId)
          ? localize("Chưa đủ phòng trống sạch cùng hạng. Hãy kiểm tra lại sau.", "Not enough clean rooms of this type. Check again later.")
          : localize("Đã cập nhật phòng trống. Hãy chọn lại căn còn thiếu. Thông tin khách vẫn được giữ.", "Availability updated. Choose the missing room. Guest details retained."));
    } catch (error) {
      if (revision !== checkInRequest.current) return;
      setAvailableRooms([]);
      const denied = [401, 403].includes(getApiErrorStatus(error) ?? 0);
      if (denied) setCheckInGuard("blocked");
      setCheckInFeedback(denied ? localize("Không còn quyền xem đơn. Hãy kiểm tra tài khoản.", "Access denied. Check your account.")
        : localize("Chưa tải được dữ liệu mới. Thử đọc lại, không gửi lại yêu cầu nhận phòng.", "Latest details unavailable. Retry lookup without resubmitting check-in."));
    } finally {
      if (revision === checkInRequest.current) setIsActionLoading(false);
    }
  };

  const updateGuestDraft = (key: string, guestIndex: number, patch: Partial<CheckInGuestDraft>) => {
    setCheckInDrafts((prev) =>
      prev.map((item) => item.key === key ? {
        ...item,
        guests: item.guests.map((guest, index) => index === guestIndex ? { ...guest, ...patch } : guest),
      } : item)
    );
  };

  const addGuestDraft = (key: string) => {
    const draft = checkInDrafts.find((item) => item.key === key);
    if (!draft) return;
    if (draft.guests.length >= draft.maxGuestsPerRoom) {
      showToast(localize(
        `Hạng phòng này chỉ chứa tối đa ${draft.maxGuestsPerRoom} khách/phòng.`,
        `This room type allows at most ${draft.maxGuestsPerRoom} guests per room.`,
      ), "error");
      return;
    }
    setCheckInDrafts((prev) => prev.map((item) =>
      item.key === key ? { ...item, guests: [...item.guests, { ...emptyGuest, isPrimary: false }] } : item
    ));
  };

  const removeGuestDraft = (key: string, guestIndex: number) => setCheckInDrafts((prev) => prev.map((item) =>
    item.key === key ? { ...item, guests: item.guests.filter((_, index) => index !== guestIndex) } : item
  ));

  const handleConfirmReservation = async (reservation: ReservationItem) => {
    const operationScope = `reservation:${reservation.id}:CONFIRM`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/confirm/${reservation.id}`,
        undefined,
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      showToast("Đã xác nhận reservation", "success");
      await loadReservations();
    } catch (error: unknown) {
      showToast(getApiErrorMessage(error, "Không thể confirm reservation"), "error");
    } finally {
      setIsActionLoading(false);
    }
  };

  const handleCancellationDecision = async (reservation: ReservationItem, decision: CancellationDecision, confirmed = false) => {
    if (decision === "approve_refund" && !confirmed) {
      setRefundChannel("MANUAL_BANK_TRANSFER");
      setCancellationPenaltyAmount("0");
      setCancellationPenaltyReasonCode("NO_PENALTY");
      setCancellationPenaltyNote("");
      setCancellationPenaltyError("");
      setRefundMethodTarget({ reservation, context: "CANCELLATION" });
      return;
    }
    const isApprove = decision !== "reject";
    const refundPayment = decision === "approve_refund";
    const paidAmount = Math.max(0, reservation.paidAmount || 0);
    const penaltyAmount = refundPayment ? Number(cancellationPenaltyAmount) : paidAmount;
    if (refundPayment && (!/^\d+$/.test(cancellationPenaltyAmount) || !Number.isSafeInteger(penaltyAmount)
      || penaltyAmount < 0 || penaltyAmount > paidAmount)) {
      setCancellationPenaltyError(`Tiền phạt phải là số nguyên từ 0 đến ${formatVND(paidAmount)}.`);
      return;
    }
    if (refundPayment && penaltyAmount > 0
      && (!cancellationPenaltyReasonCode.trim() || !cancellationPenaltyNote.trim())) {
      setCancellationPenaltyError("Khoản phạt lớn hơn 0 bắt buộc có loại chính sách và căn cứ áp dụng.");
      return;
    }
    const cancellationRefundChannel = "MANUAL_BANK_TRANSFER" as const;
    const actionLabel = decision === "approve_refund" ? "xác nhận hủy và hoàn toàn bộ tiền đã trả" : decision === "approve_no_refund" ? "xác nhận hủy không hoàn tiền" : "từ chối yêu cầu hủy";
    if (!confirmed) {
      setConfirmAction({ kind: "CANCELLATION_DECISION", reservation, decision });
      return;
    }
    const operationScope = `reservation:${reservation.id}:CANCEL:${decision}:${penaltyAmount}:${refundPayment ? cancellationRefundChannel : "NONE"}`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/cancel/${reservation.id}/${isApprove ? "approve" : "reject"}`,
        isApprove ? {
          refundPayment,
          cancellationPenaltyAmount: penaltyAmount,
          penaltyReasonCode: refundPayment ? cancellationPenaltyReasonCode.trim() : "FULL_FORFEITURE",
          ...(refundPayment && cancellationPenaltyNote.trim()
            ? { penaltyNote: cancellationPenaltyNote.trim() }
            : {}),
          ...(refundPayment ? { refundChannel: cancellationRefundChannel } : {}),
        } : undefined,
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      setRefundMethodTarget(null);
      await loadReservations();
      if (refundPayment) {
        const state = await openReadyManualRefundForReservation(reservation.id);
        showToast(state === "AWAITING_CUSTOMER_INFO"
          ? "Đã hủy và giải phóng phòng. Khoản hoàn đang chờ khách bổ sung tài khoản."
          : state === "PENDING_BANK_CONFIRMATION"
            ? "Đã nhận thông tin tài khoản; mở QR và chờ ngân hàng xác nhận tự động."
            : "Đã hủy và tạo khoản hoàn qua QR.", "success");
      } else {
        await loadPendingRefunds();
        showToast(isApprove ? (refundPayment
          ? "Đã hủy và tạo yêu cầu hoàn theo kênh đã chọn"
          : "Đã hủy không hoàn tiền") : "Đã từ chối yêu cầu hủy", "success");
      }
    } catch (error: unknown) {
      showToast(getApiErrorMessage(error, `Không thể ${actionLabel}`), "error");
    } finally {
      setIsActionLoading(false);
    }
  };

  const openStaffCancel = (reservation: ReservationItem) => {
    setCancelTarget(reservation);
    setCancelReason("");
    setCancellationPenaltyAmount("0");
    setCancellationPenaltyReasonCode("NO_PENALTY");
    setCancellationPenaltyNote("");
    setCancellationPenaltyError("");
    setRefundChannel("MANUAL_BANK_TRANSFER");
  };

  const handleStaffCancel = async () => {
    if (!cancelTarget || !cancelReason.trim()) return;
    const paidAmount = Math.max(0, cancelTarget.paidAmount || 0);
    const penaltyAmount = Number(cancellationPenaltyAmount);
    if (!/^\d+$/.test(cancellationPenaltyAmount) || !Number.isSafeInteger(penaltyAmount)
      || penaltyAmount < 0 || penaltyAmount > paidAmount) {
      setCancellationPenaltyError(`Tiền phạt phải là số nguyên từ 0 đến ${formatVND(paidAmount)}.`);
      return;
    }
    if (penaltyAmount > 0 && (!cancellationPenaltyReasonCode.trim() || !cancellationPenaltyNote.trim())) {
      setCancellationPenaltyError("Khoản phạt lớn hơn 0 bắt buộc có loại chính sách và căn cứ áp dụng.");
      return;
    }
    const refundAmount = paidAmount - penaltyAmount;
    const refundPayment = refundAmount > 0;
    const operationScope = `reservation:${cancelTarget.id}:CANCEL_STAFF:${penaltyAmount}:${refundPayment ? refundChannel : "NONE"}`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(`/api/reservations/cancel/${cancelTarget.id}/staff`, {
        cancellationReason: cancelReason.trim(),
        refundPayment,
        cancellationPenaltyAmount: penaltyAmount,
        penaltyReasonCode: penaltyAmount > 0 ? cancellationPenaltyReasonCode.trim() : "NO_PENALTY",
        ...(cancellationPenaltyNote.trim() ? { penaltyNote: cancellationPenaltyNote.trim() } : {}),
        ...(refundPayment ? { refundChannel } : {}),
      }, {
        headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) },
      });
      clearIdempotencyKey(operationScope);
      const reservationId = cancelTarget.id;
      setCancelTarget(null);
      await loadReservations();
      if (refundPayment && refundChannel === "MANUAL_BANK_TRANSFER") {
        const state = await openReadyManualRefundForReservation(reservationId);
        showToast(state === "AWAITING_CUSTOMER_INFO"
          ? "Đã hủy và giải phóng phòng. Khoản hoàn đang chờ khách bổ sung tài khoản."
          : state === "PENDING_BANK_CONFIRMATION"
            ? localize("Đã hủy đơn và giải phóng phòng. Xem khoản hoàn trong mục QR.", "Reservation cancelled and rooms released. Check the refund in the QR screen.")
            : "Đã hủy và tạo khoản hoàn qua QR.", "success");
      } else if (refundPayment && refundChannel === "CASH_AT_COUNTER") {
        const opened = await openPendingCashRefundForReservation(reservationId);
        showToast(opened
          ? "Đã hủy và giải phóng phòng. Khoản hoàn tiền mặt đang chờ giao cho khách."
          : "Đã hủy và ghi nhận khoản cần hoàn tiền mặt.", "success");
      } else {
        await loadPendingRefunds();
        showToast(refundPayment
          ? "Đã hủy và tạo yêu cầu hoàn theo kênh đã chọn"
          : "Đã hủy không hoàn tiền", "success");
      }
    } catch (error: unknown) {
      showToast(getApiErrorMessage(error, "Không thể hủy reservation"), "error");
    } finally {
      setIsActionLoading(false);
    }
  };

  const openRoomHoldRelease = (reservation: ReservationItem) => {
    setRoomHoldReleaseTarget(reservation);
    setRoomHoldReleaseReasonCode("CUSTOMER_ABANDONED_PAYMENT");
    setRoomHoldReleaseNote("");
    setRoomHoldReleaseError("");
  };

  const submitRoomHoldRelease = async () => {
    if (!roomHoldReleaseTarget) return;
    if (!roomHoldReleaseReasonCode.trim() || !roomHoldReleaseNote.trim()) {
      setRoomHoldReleaseError("Mã lý do và ghi chú là bắt buộc.");
      return;
    }
    const operationScope = `reservation:${roomHoldReleaseTarget.id}:ROOM_HOLD_RELEASE`;
    setIsActionLoading(true);
    setRoomHoldReleaseError("");
    try {
      await apiClient.post(`/api/reservations/${roomHoldReleaseTarget.id}/room-holds/release`, {
        reasonCode: roomHoldReleaseReasonCode.trim(),
        note: roomHoldReleaseNote.trim(),
      }, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } });
      clearIdempotencyKey(operationScope);
      setRoomHoldReleaseTarget(null);
      await loadReservations();
      showToast("Đã nhả RoomHold và ghi lại người thao tác cùng lý do", "success");
    } catch (error: unknown) {
      setRoomHoldReleaseError(getApiErrorMessage(error, "Không thể nhả RoomHold"));
    } finally {
      setIsActionLoading(false);
    }
  };

  const handleMarkNoShow = async (reservation: ReservationItem) => {
    const operationScope = `reservation:${reservation.id}:NO_SHOW`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/no-show/${reservation.id}`,
        undefined,
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      showToast("Đã đánh dấu khách không đến", "success");
      await loadReservations();
    } catch (error: unknown) {
      showToast(getApiErrorMessage(error, "Không thể đánh dấu khách không đến"), "error");
    } finally {
      setIsActionLoading(false);
    }
  };

  useEffect(() => {
    if (!invoiceRequest) return;
    const { id, trigger } = invoiceRequest;
    const controller = new AbortController();
    const { signal } = controller;

    // Retire only this preview when the operator starts another task.
    const moveOn = (event: Event) => {
      if (!(event.target instanceof Element) || trigger.contains(event.target)) return;
      if (event.type === "click" && !event.target.closest("button, a[href], input, select, textarea, [role=button]")) return;
      controller.abort();
      setInvoiceRequest(null);
    };
    document.addEventListener("focusin", moveOn, { capture: true, signal });
    document.addEventListener("click", moveOn, { capture: true, signal });

    const load = async () => {
      try {
        const response = await apiClient.get(`/api/reservations/${id}/invoice`, { signal });
        if (signal.aborted || activeModalPanel()) return;
        const invoice = toData<ReservationInvoice>(response);
        if (!invoice) throw new Error("Không thể tải hóa đơn");
        setInvoicePreview({ invoice, trigger });
      } catch (error: unknown) {
        if (signal.aborted || activeModalPanel()) return;
        failedInvoiceTrigger.current = trigger;
        showToast(getApiErrorMessage(error, "Không thể tải hóa đơn reservation"), "error");
      } finally {
        if (!signal.aborted) setInvoiceRequest(null);
      }
    };
    void load();
    return () => controller.abort();
  }, [invoiceRequest, showToast]);

  useEffect(() => {
    // Wait for React to re-enable the button. Never take focus from a newer task.
    const trigger = failedInvoiceTrigger.current;
    if (!trigger || isActionLoading) return;
    failedInvoiceTrigger.current = null;
    if (document.activeElement === document.body && !activeModalPanel()) {
      restoreModalTrigger(trigger);
    }
  }, [isActionLoading]);

  const handleSubmitCheckIn = async () => {
    if (!selectedReservation || isActionLoading || checkInGuard !== "ready") return;
    const revision = ++checkInRequest.current;
    const invalid = checkInDrafts.some((draft) => !draft.roomId || draft.guests.length === 0
      || draft.guests.some((guest) => {
        const phoneDigits = guest.phone.replace(/[\s().+-]/g, "");
        return guest.fullName.trim().length < 2
          || guest.fullName.trim().length > 100
          || (Boolean(guest.phone.trim()) && !/^\d{8,15}$/.test(phoneDigits))
          || (Boolean(guest.email.trim()) && (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(guest.email.trim()) || guest.email.trim().length > 254))
          || guest.idCardNumber.trim().length > 50;
      })
      || draft.guests.filter((guest) => guest.isPrimary).length !== 1);
    if (invalid) {
      showToast("Mỗi phòng cần có khách lưu trú và đúng một khách đại diện", "error");
      return;
    }
    const roomOverCapacity = checkInDrafts.find(
      (draft) => draft.guests.length > draft.maxGuestsPerRoom,
    );
    if (roomOverCapacity) {
      showToast(localize(
        `${roomOverCapacity.roomTypeName} chỉ chứa tối đa ${roomOverCapacity.maxGuestsPerRoom} khách/phòng.`,
        `${roomOverCapacity.roomTypeNameEn || roomOverCapacity.roomTypeName} allows at most ${roomOverCapacity.maxGuestsPerRoom} guests per room.`,
      ), "error");
      return;
    }
    const assignedRoomIds = checkInDrafts.map((draft) => draft.roomId);
    if (new Set(assignedRoomIds).size !== assignedRoomIds.length) {
      showToast(localize("Mỗi phòng thực tế chỉ được gán một lần trong lượt nhận phòng.", "Each physical room can only be assigned once during check-in."), "error");
      return;
    }
    const operationScope = `reservation:${selectedReservation.id}:CHECKIN:${checkInDrafts.map((draft) => draft.roomId).join("-")}`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/check-in/${selectedReservation.id}`,
        checkInDrafts.map((draft) => ({
          roomId: Number(draft.roomId),
          reservationRoomId: draft.reservationRoomId,
          guests: draft.guests.map((guest) => ({
            ...guest,
            email: guest.email || undefined,
            idCardNumber: guest.idCardNumber || undefined,
          })),
        })),
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      if (revision !== checkInRequest.current) return;
      showToast(localize("Đã nhận phòng", "Checked in"), "success");
      setSelectedReservation(null);
      setCheckInDrafts([]);
      setAvailableRooms([]);
      await loadReservations();
    } catch (error: unknown) {
      if (revision !== checkInRequest.current) return;
      const status = getApiErrorStatus(error);
      const code = getApiErrorCode(error);
      if (!status || status >= 500 || status === 408) {
        setCheckInGuard("unknown");
        setCheckInFeedback(localize("Chưa rõ kết quả nhận phòng. Kiểm tra đơn trước, đừng gửi lại.", "Check-in result unknown. Check the booking before any retry."));
      } else if (status === 401 || status === 403 || code === 5086) {
        setCheckInGuard("blocked");
        setCheckInFeedback(localize("Phiên hoặc quyền đã thay đổi. Hãy kiểm tra tài khoản.", "Your session or permissions changed. Check your account."));
      } else if ([5011, 5007, 5030, 5031, 5032, 5033].includes(code ?? 0)) {
        await refreshCheckInChoices("refresh");
      } else {
        setCheckInFeedback(getApiErrorMessage(error, localize("Kiểm tra lại thông tin nhận phòng.", "Check the guest and room details.")));
      }
    } finally {
      if (revision === checkInRequest.current) setIsActionLoading(false);
    }
  };

  const openFinalPayment = useCallback(async (reservation: ReservationItem, editFee = false, afterTender = false) => {
    setSelectedReservation(reservation);
    setCashNotice(null);
    setCashierShiftRequired(false);
    setCheckInDrafts([]);
    setAvailableRooms([]);
    setIsActionLoading(true);
    try {
      const [reconciliationRes, detailRes] = await Promise.all([
        apiClient.get(`/api/reservations/${reservation.id}/checkout-reconciliation`),
        apiClient.get(`/api/reservations/${reservation.id}`),
      ]);
      const reconciliation = toData<CheckoutReconciliationApi>(reconciliationRes);
      const earlyAdjustment = reconciliation.earlyCheckoutAdjustment || 0;
      const lateFee = reconciliation.lateCheckoutFee || 0;
      const additionalFee = reconciliation.checkoutAdditionalFee || 0;
      const addOnServiceAmount = reconciliation.addOnServiceAmount || 0;
      const fallbackRoomCharge = Math.max(
        0,
        reconciliation.requiredAmount - lateFee - additionalFee - addOnServiceAmount,
      );
      const roomCharge = reconciliation.actualRoomCharge ?? fallbackRoomCharge;
      const detail = toData<ReservationItem>(detailRes);
      setSelectedReservation(detail);
      if (afterTender && detail.id === reservation.id && detail.paidAmount != null) {
        // A lost cash response can leave both the cached list and a focus read stale.
        invalidateGetCache("/api/reservations?");
        reservationsRequest.current++;
        setReservations(rows => rows.map(row => row.id === detail.id
          ? { ...row, paidAmount: detail.paidAmount }
          : row));
      }
      setFinalPayment({
        reservationId: reconciliation.reservationId,
        calculatedAt: reconciliation.calculatedAt,
        paymentRevision: reconciliation.paymentRevision,
        reservationVersion: reconciliation.reservationVersion,
        pendingWholeStayAmount: reconciliation.pendingWholeStayAmount,
        qrMismatch: reconciliation.qrMismatch,
        outdatedCheckoutRefundId: reconciliation.outdatedCheckoutRefundId,
        checkoutPayoutNeedsReview: reconciliation.checkoutPayoutNeedsReview,
        pricingVersion: reconciliation.pricingVersion,
        totalAmount: reconciliation.requiredAmount,
        roomCharge,
        plannedRoomCharge:
          reconciliation.plannedRoomCharge ?? roomCharge + earlyAdjustment,
        roomChargeLines: reconciliation.roomChargeLines || [],
        extraGuestCharge: reconciliation.extraGuestCharge || 0,
        extraGuestLines: reconciliation.extraGuestLines || [],
        postCommitmentRoomIncrease:
          reconciliation.postCommitmentRoomIncrease || 0,
        paidAmount: reconciliation.acceptedAmount,
        remainingAmount: reconciliation.outstandingAmount,
        privateSurplus: reconciliation.privateSurplus,
        lateCheckoutFee: lateFee,
        earlyCheckoutAdjustment: earlyAdjustment,
        checkoutAdditionalFee: additionalFee,
        addOnServiceAmount,
        refundableAmount: Math.max(0, reconciliation.deltaAmount ?? 0) + (reconciliation.uncoveredRefundAmount ?? 0),
        fullyPaid: reconciliation.status === "MATCHED",
        reconciliationStatus: reconciliation.status,
        blockingReasons: (reconciliation.blockingReasons || []).filter(reason =>
          !/^Còn thừa \d+ VND cần hoàn$/.test(reason) || (reconciliation.refundPending && !reconciliation.qrMismatch)),
        reservedRefundAmount: reconciliation.reservedRefundAmount || 0,
        uncoveredRefundAmount: reconciliation.uncoveredRefundAmount || 0,
        previousRefundChannels: reconciliation.previousRefundChannels,
        paymentPending: reconciliation.paymentPending,
        roomFolioInProgress: reconciliation.roomFolioInProgress,
        refundPending: reconciliation.refundPending,
      });
      if (editFee) {
        setRefundAdditionalFee(String(additionalFee));
        setRefundFeeReasonCode("LATE_SERVICE_CHARGE");
        setRefundFeeReason("");
        setRefundFeeError("");
        setIsRefundFeeOpen(true);
      }
      return reconciliation;
    } catch (error: unknown) {
      setFinalPayment(null);
      showToast(getApiErrorMessage(error, "Không thể tải đối soát checkout"), "error");
    } finally {
      setIsActionLoading(false);
    }
  }, [showToast]);

  const openReservationAudit = async (reservation: ReservationItem) => {
    if (!isAdmin) return;
    setReservationAuditTarget(reservation);
    setReservationAuditLogs([]);
    setReservationAuditError("");
    setIsReservationAuditLoading(true);
    try {
      const response = await apiClient.get(`/api/reservations/${reservation.id}/audit-logs`);
      setReservationAuditLogs(toData<ReservationAuditItem[]>(response) || []);
    } catch (error: unknown) {
      setReservationAuditError(getApiErrorMessage(error, "Không thể tải lịch sử hoạt động"));
    } finally {
      setIsReservationAuditLoading(false);
    }
  };

  const [deskQr, setDeskQr] = useState<DeskQr | null>(null);
  const qrFilters = { searchQuery, linkedReservationCode, selectedStatus, operationsFilter, paymentFilter,
    stayDate, timeScope, timeGrouping, serviceQueueOnly };

  // The fragment belongs only to the reservations desk. It never changes the public payment URL.
  useEffect(() => {
    if (!operatorScope) return;
    const restore = () => {
      const transactionId = new URLSearchParams(window.location.hash.slice(1)).get("desk-qr");
      if (!transactionId || !/^[\w-]+$/.test(transactionId) || window.location.search) {
        setDeskQr(null);
        return;
      }
      // A same-tab fragment change must not stack a QR over a different reservation.
      if (isActionLoading || tenderBusy.current || tender || departureTarget || isRefundFeeOpen
        || (selectedReservation && (!finalPayment || (selectedReservation.roomTypes?.reduce((n, line) => n + line.quantity, 0) ?? 0) > 1))) {
        window.history.replaceState(null, "", "/dashboard/reservations");
        return;
      }
      if (finalPayment) {
        setSelectedReservation(null);
        setFinalPayment(null);
      }
      const stored = browserSession.getItem("desk-payment-qr");
      let context;
      try {
        context = stored && JSON.parse(stored);
      } catch {
        browserSession.removeItem("desk-payment-qr");
      }
      if (context?.transactionId === transactionId) {
        if (context.operator !== operatorScope) {
          browserSession.removeItem("desk-payment-qr");
          window.history.replaceState(null, "", "/dashboard/reservations");
          setDeskQr(null);
          return;
        }
        const filters: typeof qrFilters = context.filters;
        if (filters && typeof filters.searchQuery === "string" && typeof filters.linkedReservationCode === "string"
          && typeof filters.serviceQueueOnly === "boolean" && typeof filters.stayDate === "string"
          && (!filters.stayDate || Number.isFinite(Date.parse(filters.stayDate)))
          && ["ALL", "DRAFT", "PAYMENT_PENDING", "CONFIRMED", "CANCELLATION_PENDING", "CANCELLED", "CHECKED_IN", "CHECKED_OUT", "NO_SHOW"].includes(filters.selectedStatus)
          && ["ALL", "LEGACY", "WAITING", "PAUSED", "READY", "RESTORE", "CONTACT"].includes(filters.operationsFilter)
          && ["ALL", "UNPAID", "PARTIAL", "PAID"].includes(filters.paymentFilter)
          && ["ALL", "TODAY", "WEEK", "MONTH"].includes(filters.timeScope)
          && ["DAY", "WEEK", "MONTH"].includes(filters.timeGrouping)) {
          setSearchQuery(filters.searchQuery);
          setLinkedReservationCode(filters.linkedReservationCode);
          setSelectedStatus(filters.selectedStatus);
          setOperationsFilter(filters.operationsFilter);
          setPaymentFilter(filters.paymentFilter);
          setStayDate(filters.stayDate);
          setTimeScope(filters.timeScope);
          setTimeGrouping(filters.timeGrouping);
          setServiceQueueOnly(filters.serviceQueueOnly);
        }
      }
      setDeskQr({ transactionId, bookingId: context?.transactionId === transactionId ? context.bookingId : undefined });
    };
    restore();
    window.addEventListener("hashchange", restore);
    return () => window.removeEventListener("hashchange", restore);
  }, [operatorScope, isActionLoading, tender, departureTarget, isRefundFeeOpen, selectedReservation, finalPayment]);

  const leaveDeskQr = (item?: ReservationItem, view = false) => {
    setDeskQr(null);
    browserSession.removeItem("desk-payment-qr");
    if (item && view) {
      // Same exact code and anchor used by Dashboard → Guests → View reservation.
      window.history.replaceState(null, "", "/dashboard/reservations?reservationCode="
        + encodeURIComponent(item.reservationCode) + "#reservation-list-title");
      setSearchQuery(item.reservationCode);
      setLinkedReservationCode(item.reservationCode);
      setSelectedStatus("ALL");
      setOperationsFilter("ALL");
      setPaymentFilter("ALL");
      setStayDate("");
      setTimeScope("ALL");
      setServiceQueueOnly(false);
      invalidateGetCache("/api/reservations?");
      viewedFromQr.current = { request: reservationsRequest.current, item };
      setIsLoading(false);
      setReservations(rows => [item, ...rows.filter(row => row.id !== item.id)]);
    } else {
      window.history.replaceState(null, "", "/dashboard/reservations");
      if (item?.status === "CHECKED_IN") {
        void openFinalPayment(item, false, true);
        return;
      }
    }
    window.requestAnimationFrame(() => {
      const list = document.getElementById("reservation-list-title");
      list?.focus({ preventScroll: true });
      list?.scrollIntoView({ block: "center" });
    });
  };


  const openTender = async (method: Tender["method"]) => {
    if (!selectedReservation || !finalPayment || !operatorScope || isActionLoading || tenderBusy.current
      || finalPayment.refundPending || finalPayment.reservationId !== selectedReservation.id) return;
    setCashNotice(null);
    if (method === "SEPAY") {
      setTender({ method, operator: operatorScope });
      return;
    }
    tenderBusy.current = true;
    setIsActionLoading(true);
    try {
      const { data: current } = await apiClient.get<{
        success: boolean; data?: { id: number; status: string } | null;
      }>("/api/accounting/cashier-shifts/current", { headers: { "X-Desk-Operator": operatorScope } });
      if (!current?.success) throw new Error("Missing cashier shift data");
      const shift = current.data;
      if ((!shift && !isAdmin) || (shift && shift.status !== "OPEN")) {
        setCashierShiftRequired(true);
        setCashNotice({ message: localize("Cần mở ca thu ngân của chính bạn trước khi nhận tiền mặt.",
          "Open your own cashier shift before collecting cash.") });
        return;
      }
      setCashierShiftRequired(false);
      setTender({ method, operator: operatorScope, shiftId: shift?.id ?? 0 });
    } catch (error: unknown) {
      setCashNotice({ message: getApiErrorMessage(error, localize("Không thể xác minh ca thu ngân. Hãy kiểm tra lại.",
        "Unable to verify the cashier shift.")) });
    } finally {
      tenderBusy.current = false;
      setIsActionLoading(false);
    }
  };

  const confirmTender = async (amount: number) => {
    if (!selectedReservation || !finalPayment || !tender || isActionLoading || tenderBusy.current
      || finalPayment.refundPending || finalPayment.reservationId !== selectedReservation.id) return;
    if (operatorScope !== tender.operator || !finalPayment.paymentRevision || finalPayment.reservationVersion == null) {
      setTender(null);
      setCashNotice({ message: localize("Phiên thu tiền đã thay đổi. Hãy mở lại đơn.", "Session changed. Reopen the reservation.") });
      return;
    }
    const cash = tender.method === "CASH";
    const balance = finalPayment.totalAmount - finalPayment.paidAmount;
    const wholeStay = {
      intent: amount > balance ? "ADVANCE" : amount === balance ? "FULL" : "PARTIAL",
      operator: tender.operator, shiftId: tender.shiftId, balance, version: finalPayment.reservationVersion,
    };
    const body = {
      bookingId: selectedReservation.id, provider: tender.method, purpose: "FINAL_PAYMENT",
      expectedAmount: amount, paymentRevision: finalPayment.paymentRevision, wholeStay,
    };
    const operationScope = ["payment", operatorScope, selectedReservation.id, tender.method, tender.shiftId,
      wholeStay.intent, wholeStay.version, balance, body.paymentRevision, amount].join(":");
    const issue = () => apiClient.post(cash ? "/api/payments/cash" : "/api/payments/create", body, {
      headers: {
        "X-Desk-Operator": operatorScope,
        ...(cash ? { "X-Cashier-Shift": String(tender.shiftId) } : {}),
        "Idempotency-Key": getOrCreateIdempotencyKey(operationScope),
      },
    });
    tenderBusy.current = true;
    setIsActionLoading(true);
    setCashNotice(null);
    try {
      // Only an explicitly cancelled or expired QR permits replacing the key.
      const res = await issue().catch((error: unknown) => {
        if (cash || getApiErrorCode(error) !== 5085) throw error;
        clearIdempotencyKey(operationScope);
        return issue();
      });
      const payment = toData<PaymentUrlPayload & { acceptedAmount?: number; replayed?: boolean }>(res);
      if (!payment?.transactionId || payment.bookingId !== selectedReservation.id
        || payment.expectedAmount !== amount) throw new Error("Unverified payment response");
      if (!cash && payment.status === "PENDING" && payment.qrCodeUrl
        && payment.expiresAtUtc && Date.parse(payment.expiresAtUtc) > Date.now()) {
        clearIdempotencyKey(operationScope);
        const source = { transactionId: payment.transactionId, bookingId: payment.bookingId };
        browserSession.setItem("desk-payment-qr", JSON.stringify({ ...source, operator: operatorScope, filters: qrFilters }));
        window.history.replaceState(null, "", "/dashboard/reservations#desk-qr=" + encodeURIComponent(source.transactionId));
        closeReservationModal();
        setDeskQr(source);
        return;
      }
      if (payment.status !== "SUCCESS") throw new Error("Unverified payment status");
      clearIdempotencyKey(operationScope);
      const latest = await openFinalPayment(selectedReservation, false, true);
      if (cash && !payment.replayed && payment.acceptedAmount === amount
        && latest?.acceptedAmount === finalPayment.paidAmount + amount) {
        setCashNotice({ success: true, message: "Đã ghi nhận thanh toán tiền mặt" });
      } else if (latest) {
        setCashNotice({ message: "Hãy đối chiếu giao dịch đã ghi nhận trước khi thu tiếp." });
      } else {
        showToast("Chưa tải được số dư mới. Kiểm tra giao dịch trước khi thu tiếp.", "info");
      }
    } catch (error: unknown) {
      const message = getApiErrorMessage(error, "Chưa rõ kết quả. Hãy đối chiếu trước khi thu tiếp.");
      const latest = await openFinalPayment(selectedReservation, false, true);
      if (!latest) showToast(message, "error");
      else {
        if (getApiErrorCode(error) === 5090) setCashierShiftRequired(true);
        setCashNotice({ message: latest.acceptedAmount > finalPayment.paidAmount
          ? "Số tiền đã thu vừa được cập nhật. Hãy đối chiếu trước khi thu tiếp." : message });
      }
    } finally {
      setTender(null);
      tenderBusy.current = false;
      setIsActionLoading(false);
    }
  };

  const handleCheckOut = async () => {
    if (!selectedReservation) return;
    const operationScope = `reservation:${selectedReservation.id}:CHECKOUT`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/check-out/${selectedReservation.id}`,
        undefined,
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      showToast("Check-out thành công", "success");
      setSelectedReservation(null);
      setFinalPayment(null);
      await loadReservations();
    } catch (error: unknown) {
      const message = getApiErrorMessage(error, "Không thể trả phòng. Hãy kiểm tra lại đơn.");
      if (await openFinalPayment(selectedReservation)) setCashNotice({ message });
      else showToast(message, "error");
    } finally {
      setIsActionLoading(false);
    }
  };

  const openCheckoutAdditionalFee = () => {
    setRefundAdditionalFee(String(finalPayment?.checkoutAdditionalFee || 0));
    setRefundFeeReasonCode("LATE_SERVICE_CHARGE");
    setRefundFeeReason("");
    setRefundFeeError("");
    setIsRefundFeeOpen(true);
  };

  const closeCheckoutFee = () => {
    setIsRefundFeeOpen(false);
    if (departureTarget) {
      setFinalPayment(null);
      setSelectedReservation(null);
    }
  };

  const handleCheckoutAdditionalFee = async () => {
    if (!selectedReservation || !finalPayment) return;
    const additionalFee = Number(refundAdditionalFee.replace(/[^0-9]/g, ""));
    if (!Number.isSafeInteger(additionalFee) || additionalFee < 0) {
      setRefundFeeError("Phụ phí phải là số nguyên không âm.");
      return;
    }
    if (!refundFeeReasonCode.trim() || !refundFeeReason.trim()) {
      setRefundFeeError("Vui lòng chọn mã lý do và ghi chú điều chỉnh phụ phí.");
      return;
    }
    const operationScope = `reservation:${selectedReservation.id}:CHECKOUT_FEE:${additionalFee}`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/check-out/${selectedReservation.id}/additional-fee`,
        {
          additionalFee,
          reasonCode: refundFeeReasonCode.trim(),
          reason: refundFeeReason.trim(),
        },
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      showToast("Đã cập nhật phụ phí checkout", "success");
      closeCheckoutFee();
      await loadReservations();
      if (!departureTarget) await openFinalPayment(selectedReservation);
    } catch (error: unknown) {
      setRefundFeeError(getApiErrorMessage(error, "Không thể cập nhật phụ phí"));
    } finally {
      setIsActionLoading(false);
    }
  };

  const openCheckoutEscalation = () => {
    setCheckoutEscalationForm({ reasonCode: "PROVIDER_EVENT_UNMATCHED", note: "" });
    setCheckoutEscalationError("");
    setIsCheckoutEscalationOpen(true);
  };

  const submitCheckoutEscalation = async () => {
    if (!selectedReservation || !checkoutEscalationForm.note.trim()) {
      setCheckoutEscalationError("Vui lòng mô tả lỗi đã kiểm tra và chưa thể xử lý bằng nghiệp vụ bình thường.");
      return;
    }
    const scope = `reservation:${selectedReservation.id}:CHECKOUT_RECONCILIATION_REQUEST`;
    setIsActionLoading(true);
    setCheckoutEscalationError("");
    try {
      await apiClient.post(
        `/api/reservations/${selectedReservation.id}/checkout-reconciliation-requests`,
        {
          reasonCode: checkoutEscalationForm.reasonCode,
          note: checkoutEscalationForm.note.trim(),
        },
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } },
      );
      clearIdempotencyKey(scope);
      setIsCheckoutEscalationOpen(false);
      showToast("Đã gửi kết quả đối soát cho quản trị viên. Đơn vẫn đang lưu trú.", "success");
    } catch (error: unknown) {
      setCheckoutEscalationError(getApiErrorMessage(error, "Không thể gửi yêu cầu quản lý đối soát"));
    } finally {
      setIsActionLoading(false);
    }
  };

  const withdrawOutdatedProposal = async () => {
    const id = finalPayment?.outdatedCheckoutRefundId;
    if (!id || !selectedReservation || selectedReservation.id !== finalPayment?.reservationId || isActionLoading) return;
    const scope = "checkout-review:" + id;
    let warning: string | undefined;
    setIsActionLoading(true);
    try {
      await apiClient.patch("/api/payments/refunds/" + id + "/cancel", {
        reason: "Tính lại khoản chưa chi do chi phí lưu trú đã thay đổi", recheckCheckout: true,
      }, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
      clearIdempotencyKey(scope);
      // Keep the cancelled item out of the last known queue even if its refresh fails.
      setPendingRefunds(current => current.filter(refund => refund.refundId !== id));
    } catch (error: unknown) {
      warning = getApiErrorMessage(error, "Hãy kiểm tra lại khoản hoàn trước khi tiếp tục.");
      // A lost PATCH response may hide a committed withdrawal and leave the list cached.
      invalidateGetCache("/api/reservations?");
    } finally {
      await Promise.all([loadReservations(), loadPendingRefunds()]);
      const updated = await openFinalPayment(selectedReservation);
      if (updated && warning) setCashNotice({ message: warning });
      setIsActionLoading(false);
    }
  };

  const checkoutReview = finalPayment && <>
    {finalPayment.checkoutPayoutNeedsReview && (
      <p className="mb-3 font-bold">{localize(
        "Chi phí đã thay đổi khi đang hoàn tiền. Không chi thêm. Hãy xác minh kết quả khoản đang xử lý.",
        "Charges changed during the payout. Check its outcome before paying again.")}</p>
    )}
    {finalPayment.outdatedCheckoutRefundId && (
      <div className="mb-3">
        <p className="font-bold">{localize("Chi phí đã thay đổi. Không chi theo đề nghị cũ.",
          "Charges changed. Do not pay the previous amount.")}</p>
        <button type="button" disabled={isActionLoading} onClick={withdrawOutdatedProposal}
          className="mt-2 min-h-11 rounded-lg border border-amber-700 bg-white px-3 text-sm font-bold">
          {localize("Hủy đề nghị chưa chi và tính lại", "Withdraw unpaid request and recalculate")}
        </button>
      </div>
    )}
  </>;

  const handleCheckoutRefund = () => {
    if (!selectedReservation || !finalPayment || (finalPayment.refundableAmount || 0) <= 0) return;
    setRefundChannel("MANUAL_BANK_TRANSFER");
    if (!finalPayment.paymentRevision || finalPayment.reservationVersion == null
      || finalPayment.reservationId !== selectedReservation.id) {
      void openFinalPayment(selectedReservation);
      return;
    }
    confirmChannel(null);
    setRefundMethodTarget({
      reservation: selectedReservation, context: "CHECKOUT",
      quote: {
        expectedRefundAmount: (selectedReservation.roomTypes?.reduce((sum,line)=>sum+line.quantity,0) ?? 0)>1
          ? finalPayment.uncoveredRefundAmount : finalPayment.refundableAmount || 0,
        paymentRevision: finalPayment.paymentRevision, reservationVersion: finalPayment.reservationVersion,
      },
    });
  };

  const executeCheckoutRefund = async () => {
    const quote = refundMethodTarget?.quote;
    if (!selectedReservation || !quote || selectedReservation.id !== refundMethodTarget.reservation.id) return;
    if (channelChange && consentFor !== channelChange) return;
    const operationScope = `reservation:${selectedReservation.id}:CHECKOUT_REFUND:${refundChannel}:${quote.paymentRevision}:${quote.reservationVersion}:${quote.expectedRefundAmount}`;
    setIsActionLoading(true);
    try {
      await apiClient.patch(
        `/api/reservations/check-out/${selectedReservation.id}/refund`,
        { refundChannel, ...quote, ...(channelChange ? {channelChangeConfirmed:true} : {}) },
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      setRefundMethodTarget(null);
      await loadReservations();
      if ((selectedReservation.roomTypes?.reduce((sum,line)=>sum+line.quantity,0) ?? 0)>1) {
        // Reissuing may restore several sources. A different pending claim can have the same channel.
        await loadPendingRefunds();
        showToast(localize("Đã lập lại khoản hoàn. Kiểm tra đúng nguồn và người nhận trên phiếu trước khi chi.",
          "Refund reissued. Check its receipt and recipient before handover."), "success");
      } else if (refundChannel === "MANUAL_BANK_TRANSFER") {
        await openReadyManualRefundForReservation(selectedReservation.id);
        showToast("Đã tạo yêu cầu hoàn QR; hệ thống sẽ chờ ngân hàng xác nhận tự động.", "success");
      } else {
        const opened = await openPendingCashRefundForReservation(selectedReservation.id);
        showToast(opened
          ? "Đã tạo khoản hoàn tiền mặt đang chờ xác nhận đã giao tiền."
          : "Đã tạo nghĩa vụ hoàn tiền mặt.", "success");
      }
      await openFinalPayment(selectedReservation);
    } catch (error: unknown) {
      if (isRecord(error) && isRecord(error.response) && error.response.status === 409) {
        clearIdempotencyKey(operationScope);
        setRefundMethodTarget(null);
        if (await openFinalPayment(selectedReservation)) {
          setCashNotice({ message: getApiErrorMessage(error, "Hãy xem lại đối soát trước khi yêu cầu hoàn tiền.") });
        }
        return;
      }
      showToast(getApiErrorMessage(error, "Không thể tạo yêu cầu hoàn tiền"), "error");
    } finally {
      setIsActionLoading(false);
    }
  };

  const confirmRefundMethod = async () => {
    if (!refundMethodTarget) return;
    if (refundMethodTarget.context === "CANCELLATION") {
      await handleCancellationDecision(refundMethodTarget.reservation, "approve_refund", true);
      return;
    }
    await executeCheckoutRefund();
  };



  const executeConfirmAction = async () => {
    if (!confirmAction) return;
    const action = confirmAction;
    if (action.kind === "CONFIRM_RESERVATION") {
      await handleConfirmReservation(action.reservation);
    } else if (action.kind === "CANCELLATION_DECISION") {
      await handleCancellationDecision(action.reservation, action.decision, true);
    } else if (action.kind === "NO_SHOW") {
      await handleMarkNoShow(action.reservation);
    } else { return;
    }
    setConfirmAction(null);
  };

  const closeManualRefundDetails = () => {
    manualOpenSequence.current++;
    setManualRefundTarget(null);
    setRecipientDraft(null);
    setManualRefundDetails(null);
    setPayoutConfig(null);
    setManualTransferredAt("");
    setConfirmedProofId(null);
    setManualTransferError("");
    setManualFallbackReason("");
    setIsManualProofUploading(false);
    setManualQrFailed(false);
  };

  const openManualRefundDetails = async (refund: ManualRefundTarget) => {
    if (refund.refundChannel !== "MANUAL_BANK_TRANSFER") return;
    const sequence = ++manualOpenSequence.current;
    setTransferState("");
    setReceiptChangeReason("");
    setManualRefundTarget(refund);
    setRecipientDraft(null);
    setManualRefundDetails(null);
    setPayoutConfig(null);
    setManualTransferredAt("");
    setConfirmedProofId(null);
    setManualTransferError("");
    setManualFallbackReason("");
    setIsManualProofUploading(false);
    setManualQrFailed(false);
    setIsManualDetailsLoading(true);
    try {
      const detailsResponse = await apiClient.get(`/api/payments/refund/${refund.refundId}/manual-details`, { headers: { "X-Payout-Screen": qrPage() } });
      if (manualOpenSequence.current !== sequence) return;
      const details = toData<ManualRefundDetails>(detailsResponse);
      setManualRefundDetails(details);
      interruptQr(!!details.validUntil && Date.parse(details.validUntil) <= Date.now());
      if (details.awaitingBankConfirmation) {
        void apiClient.get("/api/payments/refunds/payout-config").then(response => {
          if (manualOpenSequence.current === sequence) setPayoutConfig(toData<PayoutConfig>(response));
        }).catch(() => { /* Bank status comes from the refund details. */ });
      }
      return details;
    } catch (error: unknown) {
      if (manualOpenSequence.current === sequence) {
        setManualTransferError(getApiErrorMessage(error, "Không thể tải thông tin khoản hoàn"));
      }
    } finally {
      if (manualOpenSequence.current === sequence) setIsManualDetailsLoading(false);
    }
  };

  const openReadyManualRefundForReservation = async (reservationId: number) => {
    const refunds = await loadPendingRefunds();
    const manualRows = refunds.filter((refund) => refund.bookingId === reservationId
      && refund.refundChannel === "MANUAL_BANK_TRANSFER"
      && (["AWAITING_CUSTOMER_INFO", "READY_FOR_MANUAL_TRANSFER", "REQUESTED", "PROCESSING"].includes(refund.status) || (refund.debitHistory && refund.status==="FAILED")));
    const manualRefund = manualRows.length === 1 ? manualRows[0] : undefined;
    const readyRefund = manualRefund && manualRefund.status !== "AWAITING_CUSTOMER_INFO" ? manualRefund : null;
    if (readyRefund) {
      await openManualRefundDetails(readyRefund);
      return "PENDING_BANK_CONFIRMATION" as const;
    }
    return manualRefund?.status === "AWAITING_CUSTOMER_INFO"
      ? "AWAITING_CUSTOMER_INFO" as const
      : "NOT_FOUND" as const;
  };

  const reviewState = manualRefundDetails?.debitReview;
  const reviewHold = !!reviewState?.unclassified;
  const reviewedPayment = reviewState?.history.find(row=>row.finding==="BANK_DELAY");
  const awaitingBank = Boolean(manualRefundDetails?.awaitingBankConfirmation);
  const awaitingReceipt = Boolean(manualRefundDetails?.awaitingStaffConfirmation);
  const completedRefund = manualRefundDetails?.status === "SUCCEEDED";
  const waitingForLateDebit = completedRefund && manualRefundDetails.completionMethod === "MANUAL_FALLBACK"
    && !manualRefundDetails.bankConfirmedAtUtc;
  const fallbackOpen = Boolean(!reviewHold && (isAdmin || isStaff) && awaitingBank && manualRefundDetails?.fallbackOpened);
  const reportableBookingId = isAdmin && manualRefundDetails?.canRequestRecipientCorrection ? manualRefundDetails.reservationId : undefined;
  const transferMillis = Date.parse(`${manualTransferredAt}+07:00`);
  const validTransferTime = Number.isFinite(transferMillis) && transferMillis <= Date.now();
  const receiptConflict = Boolean(recipientCheck && fallbackOpen && manualRefundDetails?.payoutReconciliationRequired
    && !manualRefundDetails.earlierTransferOnly);
  const canFinishRefund = !receiptConflict && validTransferTime && Boolean(manualTransferProof?.assetId)
    && (awaitingReceipt || (fallbackOpen && manualTransferConfirmed && Boolean(manualRefundDetails?.fallbackReason)));

  useEffect(() => {
    if (!manualRefundTarget || !(awaitingBank || awaitingReceipt || waitingForLateDebit || reviewState?.reopenAllowed || reviewHold)) return;
    let active = true;
    let inFlight = false;
    const sequence = manualOpenSequence.current;
    const timer = window.setInterval(async () => {
      if (inFlight) return;
      inFlight = true;
      try {
        const response = await apiClient.get(`/api/payments/refund/${manualRefundTarget.refundId}/manual-details`, { headers: { "X-Payout-Screen": qrPage() } });
        if (!active || manualOpenSequence.current !== sequence) return;
        const details = toData<ManualRefundDetails>(response);
        if (details.debitReview && keepReviewOpen(details.debitReview,reviewState?.snapshot)) {
          if (details.debitReview.snapshot !== reviewState?.snapshot) {
            setManualRefundDetails(details);
            setRecipientDraft(null);
            setManualTransferError(localize("Giao dịch đã thay đổi. Kiểm tra lại phiếu trước khi tiếp tục.",
              "This transaction changed. Review the updated ticket before continuing."));
            await Promise.all([loadPendingRefunds(),loadSePayReviewEvents()]);
          }
          return;
        }
        if (waitingForLateDebit) {
          if (details.bankConfirmedAtUtc) {
            // Keep the receipt the admin is currently reviewing for a correction.
            setManualRefundDetails(current => current && {
              ...current, bankConfirmedAtUtc: details.bankConfirmedAtUtc, bankReferenceCode: details.bankReferenceCode,
            });
          }
          return;
        }
        if (!details.awaitingBankConfirmation && !details.awaitingStaffConfirmation) {
          if (details.status === "SUCCEEDED") {
            setManualRefundDetails(details);
            setReceiptChangeReason("");
            showToast(details.completionMethod === "SEPAY_WEBHOOK" ? "SePay đã xác nhận tiền ra. Khoản hoàn đã hoàn tất." : "Khoản hoàn đã hoàn tất.", "success");
          } else {
            closeManualRefundDetails();
          }
          await Promise.all([loadPendingRefunds(), loadReservations()]);
          return;
        }
        setManualRefundDetails(previous => previous && previous.refundVersion > details.refundVersion ? previous : details);
        if (awaitingBank && details.awaitingStaffConfirmation) {
          setManualTransferError("");
          await loadPendingRefunds();
        }
      } catch {
        if (active) interruptQr(true);
      } finally {
        inFlight = false;
      }
    }, 5_000);
    return () => { active = false; window.clearInterval(timer); };
  }, [awaitingBank, awaitingReceipt, waitingForLateDebit, manualRefundTarget, loadPendingRefunds, loadReservations, showToast, reviewState?.snapshot, reviewState?.reopenAllowed, reviewHold, localize, loadSePayReviewEvents]);

  const openPendingCashRefundForReservation = async (reservationId: number) => {
    const refunds = await loadPendingRefunds();
    const candidates = refunds.filter((refund) => refund.bookingId === reservationId
      && refund.refundChannel === "CASH_AT_COUNTER"
      && refund.status === "REQUESTED"
      && (refund.canCompleteCash !== false || (refund.cancellationReceipt?.linked &&
        !refund.payoutStartedAt && !refund.payoutReconciliationRequired)));
    if (candidates.length !== 1) return false;
    const cashRefund = candidates[0];
    setConfirmAction({ kind: "CASH_REFUND", refund: cashRefund, preview:true });
    return true;
  };

  const refreshRefundAfterConflict = async (refund: ManualRefundTarget) => {
    const latest = await openManualRefundDetails(refund);
    if (!latest) return;
    if (latest.status === "SUCCEEDED") {
      showToast(latest.completionMethod === "SEPAY_WEBHOOK" ? "SePay đã xác nhận tiền ra. Khoản hoàn đã hoàn tất." : "Khoản hoàn đã hoàn tất.", "success");
      await Promise.all([loadPendingRefunds(), loadReservations()]);
      return;
    }
    setManualTransferError("Khoản hoàn đã thay đổi. Vui lòng đối chiếu thông tin vừa tải lại.");
  };

  const completeManualRefund = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!manualRefundTarget || !manualRefundDetails) return;
    if (completedRefund) return;

    if (!canFinishRefund || !manualTransferProof?.assetId || isManualProofUploading) {
      setManualTransferError("Vui lòng kiểm tra thời điểm chuyển và đính kèm ảnh biên lai trước khi xác nhận.");
      return;
    }

    const action = awaitingReceipt ? "confirm" : "manual-complete";
    const operationScope = `refund:${manualRefundTarget.refundId}:${action}:${manualRefundDetails.refundVersion}`;
    setIsActionLoading(true);
    setManualTransferError("");
    try {
      await apiClient.patch(`/api/payments/refund/${manualRefundTarget.refundId}/${action}`, {
        refundVersion: manualRefundDetails.refundVersion,
        recipientId: manualRefundDetails.recipientId,
        recipientVersion: manualRefundDetails.recipientVersion,
        transferredAt: manualTransferredAt.length === 16 ? `${manualTransferredAt}:00` : manualTransferredAt,
        proofAssetId: manualTransferProof.assetId,
        ...(fallbackOpen ? { fallbackReason: manualRefundDetails.fallbackReason } : {}),
      }, {
        headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) },
      });
      clearIdempotencyKey(operationScope);
      showToast(fallbackOpen ? "Đã hoàn tất hoàn tiền theo chứng từ dự phòng." : "Đã xác nhận hoàn tất và lưu biên lai hoàn tiền.", "success");
      closeManualRefundDetails();
      await Promise.all([loadPendingRefunds(), loadReservations()]);
    } catch (error: unknown) {
      if (getApiErrorStatus(error) === 409) {
        clearIdempotencyKey(operationScope);
        await refreshRefundAfterConflict(manualRefundTarget);
        return;
      }
      setManualTransferError(getApiErrorMessage(error, "Không thể xác nhận giao dịch chuyển khoản"));
    } finally {
      setIsActionLoading(false);
    }
  };

  const openAdminRefundFallback = async () => {
    if (!manualRefundTarget || !manualRefundDetails || !isAdmin) return;
    if (!manualFallbackReason.trim()) {
      setManualTransferError("Vui lòng ghi lý do cần xác nhận dự phòng.");
      return;
    }
    const operationScope = `refund:${manualRefundTarget.refundId}:OPEN_MANUAL_FALLBACK:${manualRefundDetails.refundVersion}`;
    setIsActionLoading(true);
    setManualTransferError("");
    try {
      await apiClient.patch(
        `/api/payments/refund/${manualRefundTarget.refundId}/manual-fallback/open`,
        { reason: manualFallbackReason.trim(), refundVersion: manualRefundDetails.refundVersion },
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(operationScope) } },
      );
      clearIdempotencyKey(operationScope);
      const response = await apiClient.get(`/api/payments/refund/${manualRefundTarget.refundId}/manual-details`, { headers: { "X-Payout-Screen": qrPage() } });
      setManualRefundDetails(toData<ManualRefundDetails>(response));
      setConfirmedProofId(null);
      setManualTransferredAt("");
      showToast("Đã mở xử lý dự phòng. Nhân viên có thể đối chiếu và đính kèm biên lai.", "info");
      await loadPendingRefunds();
    } catch (error: unknown) {
      setManualTransferError(getApiErrorMessage(error, "Không thể mở xác nhận dự phòng"));
    } finally {
      setIsActionLoading(false);
    }
  };

  const returnRefundToQr = async (state: "NOT_SENT" | "SENT_OR_UNKNOWN" | "VERIFIED_UNPAID", evidence?: string) => {
    if (!manualRefundTarget || !manualRefundDetails || (!isAdmin && (state !== "SENT_OR_UNKNOWN" || fallbackOpen))) return;
    const { refundId, refundVersion } = manualRefundDetails;
    const scope = `refund:${refundId}:RETURN_TO_QR:${refundVersion}:${state}`;
    setIsActionLoading(true);
    setManualTransferError("");
    try {
      await apiClient.patch(`/api/payments/refund/${refundId}/manual-fallback/return-to-qr`,
        { refundVersion, transferState: state, evidence }, { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(scope) } });
      clearIdempotencyKey(scope);
      await openManualRefundDetails(manualRefundTarget);
      await loadPendingRefunds();
    } catch (error: unknown) {
      if (getApiErrorStatus(error) === 409) {
        clearIdempotencyKey(scope);
        await refreshRefundAfterConflict(manualRefundTarget);
        return;
      }
      setManualTransferError(getApiErrorMessage(error, "Không thể chuyển về đối soát QR."));
    } finally {
      setIsActionLoading(false);
    }
  };

  const receiptUploaded = (image: UploadedImage) => {
    setReceiptChangeReason("");
    setManualRefundDetails(current => {
      if (!current || current.refundId !== manualRefundTarget?.refundId
        || (image.refundVersion != null && image.refundVersion < current.refundVersion)) return current;
      return { ...current, proofAssetId: image.assetId, proofImageUrl: image.url, proofContentType: image.contentType,
        refundVersion: image.refundVersion ?? current.refundVersion };
    });
    setConfirmedProofId(null);
    setManualTransferError("");
  };

  const walkInPending = useRef(false);
  const walkInCashRetry = useRef<{ request: string; total: number; shiftId: number; operatorId: number } | null>(null);

  const handleCreateWalkIn = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const errors: Record<string, string> = {};
    if (walkInPending.current) return;
    const expectedCheckOut = new Date(walkInForm.checkOut);
    if (!walkInForm.checkOut || Number.isNaN(expectedCheckOut.getTime()) || expectedCheckOut <= new Date()) {
      errors.checkOut = localize("Thời gian trả phòng phải sau thời điểm hiện tại.", "Check-out must be after the current time.");
    }
    const customerName = walkInForm.customerName.trim();
    const customerPhone = walkInForm.customerPhone.trim().replace(/[\s().-]/g, "");
    const customerIdCard = walkInForm.customerIdCard.trim();
    const customerEmail = walkInForm.customerEmail.trim();
    if (customerName.length < 2 || customerName.length > 100) errors.customerName = localize("Họ tên phải từ 2 đến 100 ký tự.", "Name must be 2-100 characters.");
    if (customerIdCard.length < 4 || customerIdCard.length > 50) errors.customerIdCard = localize("Số giấy tờ phải từ 4 đến 50 ký tự.", "ID number must be 4-50 characters.");
    if (!/^(0|\+84)\d{9,10}$/.test(customerPhone)) errors.customerPhone = localize("Số điện thoại phải bắt đầu bằng 0 hoặc +84 và đúng độ dài.", "Phone must start with 0 or +84 and have a valid length.");
    if (customerEmail && (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(customerEmail) || customerEmail.length > 254)) errors.customerEmail = localize("Email không đúng định dạng.", "Email format is invalid.");

    const declaredGuestCount = Number(walkInForm.guestCount);
    if (!Number.isInteger(declaredGuestCount) || declaredGuestCount < 1) errors.guestCount = localize("Số khách phải là số nguyên từ 1 trở lên.", "Guest count must be a positive whole number.");
    if (selectedWalkInRoomIds.length === 0) {
      errors.rooms = localize("Vui lòng chọn ít nhất một phòng trống sạch.", "Select at least one clean available room.");
    }
    const selectedRooms = walkInRooms.filter((room) => selectedWalkInRoomIds.includes(room.id));
    const selectedRoomCapacity = calculateSelectedGuestCapacity(selectedRooms.map((room) => ({
      quantity: 1,
      maxGuestsPerRoom: room.maxGuestsPerRoom,
    })));
    if (Number.isInteger(declaredGuestCount) && declaredGuestCount > selectedRoomCapacity) {
      errors.guestCount = localize(
        `Các phòng đã chọn chỉ chứa tối đa ${selectedRoomCapacity} khách.`,
        `The selected rooms allow at most ${selectedRoomCapacity} guests.`,
      );
    }
    const walkInGuestGroups = selectedRooms.map((room) => walkInGuestsByRoom[room.id] || []);
    selectedRooms.forEach((room) => {
      const guests = walkInGuestsByRoom[room.id] || [];
      const roomCapacity = normalizeGuestCapacity(room.maxGuestsPerRoom);
      if (guests.length === 0) errors[`room:${room.id}`] = localize(`Phòng #${room.roomName} phải có ít nhất một khách.`, `Room #${room.roomName} requires at least one guest.`);
      if (guests.filter((guest) => guest.isPrimary).length !== 1) errors[`room:${room.id}`] = localize(`Phòng #${room.roomName} phải có đúng một khách đại diện.`, `Room #${room.roomName} must have exactly one primary guest.`);
      if (guests.length > roomCapacity) errors[`room:${room.id}`] = localize(`Phòng #${room.roomName} chỉ chứa tối đa ${roomCapacity} khách.`, `Room #${room.roomName} allows at most ${roomCapacity} guests.`);
      guests.forEach((guest, guestIndex) => {
        const prefix = `guest:${room.id}:${guestIndex}`;
        const guestName = guest.fullName.trim();
        const guestPhone = guest.phone.trim().replace(/[\s().-]/g, "");
        const guestEmail = guest.email.trim();
        const guestIdCard = guest.idCardNumber.trim();
        if (guestName.length < 2 || guestName.length > 100) errors[`${prefix}:fullName`] = localize("Họ tên khách phải từ 2 đến 100 ký tự.", "Guest name must be 2-100 characters.");
        if (guestPhone && !/^(0|\+84)\d{9,10}$/.test(guestPhone)) errors[`${prefix}:phone`] = localize("Số điện thoại khách không hợp lệ.", "Guest phone is invalid.");
        if (guestEmail && (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(guestEmail) || guestEmail.length > 254)) errors[`${prefix}:email`] = localize("Email khách không đúng định dạng.", "Guest email is invalid.");
        if (guestIdCard && (guestIdCard.length < 4 || guestIdCard.length > 50)) errors[`${prefix}:idCard`] = localize("Số giấy tờ phải từ 4 đến 50 ký tự nếu được nhập.", "ID number must be 4-50 characters when provided.");
      });
    });
    const enteredGuestCount = walkInGuestGroups.reduce((total, guests) => total + guests.length, 0);
    if (Number.isInteger(declaredGuestCount) && enteredGuestCount > declaredGuestCount) {
      errors.guestCount = localize(`Đơn khai báo tối đa ${walkInForm.guestCount} khách nhưng danh sách phòng có ${enteredGuestCount} khách.`, `The reservation declares at most ${walkInForm.guestCount} guests but room lists contain ${enteredGuestCount}.`);
    }

    const selectedRoomTypeIds = new Set(selectedRooms.map((room) => room.roomTypeId));
    const activePriceOverrides = Object.entries(walkInPriceOverrides)
      .filter(([roomTypeId, draft]) => draft.enabled && selectedRoomTypeIds.has(Number(roomTypeId)))
      .map(([roomTypeId, draft]) => ({ roomTypeId: Number(roomTypeId), draft }));
    const invalidOverride = activePriceOverrides.find(({ draft }) => {
      const amount = Number(draft.amount.replace(/[^0-9]/g, ""));
      return !Number.isSafeInteger(amount) || amount < 0 || !draft.reasonCode.trim() || !draft.note.trim();
    });
    if (invalidOverride) {
      errors[`price:${invalidOverride.roomTypeId}`] = localize("Giá thay thế phải là số VND nguyên không âm và có đầy đủ lý do.", "An override must be a non-negative whole-VND amount with a documented reason.");
    }

    if (Object.keys(errors).length > 0) {
      setWalkInErrors(errors);
      const [firstKey, firstMessage] = Object.entries(errors)[0];
      showToast(firstMessage, "error");
      window.requestAnimationFrame(() => {
        document.getElementById(`walk-in-${firstKey}`)?.focus();
      });
      return;
    }
    setWalkInErrors({});

    setIsActionLoading(true);
    let createdReservation: ReservationItem | null = null;
    let checkedIn = false;
    let submitting = false;
    walkInPending.current = true;
    const walkInOperationScope = "walk-in:create-current";
    try {
      const draft = {
        customer: {
          fullName: walkInForm.customerName.trim(),
          phone: walkInForm.customerPhone.trim(),
          email: walkInForm.customerEmail.trim() || undefined,
          idCardNumber: walkInForm.customerIdCard.trim(),
        },
        checkOut: `${walkInForm.checkOut}:00`,
        guestCount: Number(walkInForm.guestCount),
        note: walkInForm.note,
        rooms: selectedRooms.map((room) => ({
          roomId: room.id,
          guests: (walkInGuestsByRoom[room.id] || []).map((guest) => ({
            ...guest,
            cashPayer: walkInPaymentMethod === "CASH" && guest === walkInPayer ? true : undefined,
            email: guest.email || undefined,
            idCardNumber: guest.idCardNumber || undefined,
          })),
        })),
        priceOverrides: activePriceOverrides.map(({ roomTypeId, draft }) => ({
          roomTypeId,
          newUnitPrice: Number(draft.amount.replace(/[^0-9]/g, "")),
          reasonCode: draft.reasonCode.trim(),
          note: draft.note.trim(),
        })),
        services: walkInSelectedAddOns,
        externalCashPayer: walkInPaymentMethod === "CASH" && walkInPayer === "visitor" ? visitorPayer.trim() : undefined,
        paymentOption: walkInPaymentMethod === "NONE" ? "UNPAID" : walkInPaymentMethod,
      };
      const path = "/api/reservations/walk-in/v2";
      const request = JSON.stringify(draft);
      let confirmed = walkInCashRetry.current;
      if (confirmed && confirmed.request !== request) {
        setWalkInErrors({ form: "Chưa rõ kết quả lần nhận phòng trước. Hãy kiểm tra đơn và sổ ca trước khi thay đổi thông tin." });
        return;
      }
      if (draft.paymentOption === "CASH" && !confirmed) {
        const payer = payerChoice?.label || draft.externalCashPayer;
        if (!payer || payer.length < 2) {
          setWalkInErrors({form: localize("Chọn người thực nộp tiền mặt.", "Select the cash payer.")});
          return;
        }
        const quote = toData<{ total: number; shiftId: number; operatorId: number }>(
          await apiClient.post(path + "/quote", draft),
        );
        if (!Number.isSafeInteger(quote.total) || quote.total <= 0) {
          setWalkInErrors({ form: "Không có số tiền hợp lệ để thu. Hãy xem lại báo giá." });
          return;
        }
        const amount = formatVND(quote.total);
        if (!window.confirm(localize(
          "Người nộp " + payer + ". Tổng tiền " + amount + ". Bạn đã nhận đủ " + amount + " tiền mặt và muốn nhận phòng cho khách?",
          "Paid by " + payer + ". The total is " + amount + ". Have you received this amount in cash and want to check in the guest?",
        ))) return;
        confirmed = { ...quote, request };
        walkInCashRetry.current = confirmed;
      }
      const command = confirmed ? { ...draft, paymentAmount: confirmed.total, expectedTotal: confirmed.total,
        expectedOperatorId: confirmed.operatorId, expectedShiftId: confirmed.shiftId } : draft;
      submitting = true;
      const createRes = await apiClient.post(path, command, {
        headers: { "Idempotency-Key": getOrCreateIdempotencyKey(walkInOperationScope) },
      });
      walkInCashRetry.current = null;
      clearIdempotencyKey(walkInOperationScope);
      const walkInResult = toData<WalkInOperationResponse>(createRes);
      createdReservation = walkInResult.reservation;
      checkedIn = walkInResult.reservationCreated;

      if (walkInPaymentMethod === "SEPAY") {
        if (walkInResult.paymentCreationStatus === "FAILED" || !walkInResult.paymentInstructions) {
          showToast(
            `Đã tạo và check-in đơn ${createdReservation.reservationCode}, nhưng chưa tạo được QR: ${walkInResult.paymentError || "Không xác định"}`,
            "error",
          );
          setIsWalkInOpen(false);
          setSelectedWalkInRoomIds([]);
          await loadReservations();
          await openFinalPayment({ ...createdReservation, status: "CHECKED_IN" });
          return;
        }
        const payment = walkInResult.paymentInstructions;
        const paymentUrl = payment?.paymentUrl || payment?.payment_url
          || (payment?.transactionId
            ? `/booking/payment-result?transactionId=${encodeURIComponent(payment.transactionId)}`
            : "");
        if (!paymentUrl) throw new Error("Backend không trả về paymentUrl");
        browserSession.setItem("staff_final_payment_reservation_id", String(createdReservation.id));
        if (paymentUrl.startsWith("/booking/payment-result?")) router.push(paymentUrl);
        else window.location.assign(paymentUrl);
        return;
      }

      showToast(
        walkInPaymentMethod === "NONE"
          ? `Đã check-in ${selectedRooms.length} phòng · ${formatVND(createdReservation.totalAmount)} · chưa thu tiền`
          : `Đã tạo, check-in và xử lý ${formatVND(createdReservation.totalAmount)} cho ${selectedRooms.length} phòng`,
        "success"
      );
      setIsWalkInOpen(false);
      setSelectedWalkInRoomIds([]);
      await loadReservations();
    } catch (error: unknown) {
      const status = getApiErrorStatus(error);
      const unknown = submitting && !createdReservation && (!status || status >= 500 || status === 408);
      if (submitting && !unknown) walkInCashRetry.current = null;
      const errorMessage = unknown
        ? "Chưa rõ kết quả nhận phòng. Không thu lại tiền. Kiểm tra đơn và sổ ca hoặc gửi lại đúng thông tin vừa xác nhận."
        : getApiErrorMessage(error, "Chưa thể nhận phòng. Hãy kiểm tra lại thông tin.");
      if (createdReservation && checkedIn) {
        // Create/check-in là các request đã commit. Không giữ form ở trạng
        // thái có thể submit lại và tạo trùng reservation khi bước thu
        // tiền phía sau thất bại.
        showToast(
          `Đã tạo và check-in đơn ${createdReservation.reservationCode}, nhưng chưa ghi nhận thanh toán: ${errorMessage}`,
          "error"
        );
        setIsWalkInOpen(false);
        setSelectedWalkInRoomIds([]);
        await loadReservations();
        await openFinalPayment({ ...createdReservation, status: "CHECKED_IN" });
      } else {
        const validationMessages = getApiValidationMessages(error);
        setWalkInErrors({
          form: validationMessages.length > 0
            ? validationMessages.join(" · ")
            : errorMessage,
        });
        showToast(errorMessage, "error");
      }
    } finally {
      walkInPending.current = false;
      setIsActionLoading(false);
    }
  };

  useEffect(() => {
    if (!pendingFinalPaymentId || reservations.length === 0) return;
    const reservation = reservations.find((item) => item.id === pendingFinalPaymentId);
    if (!reservation) return;
    setPendingFinalPaymentId(null);
    window.history.replaceState(null, "", "/dashboard/reservations");
    openFinalPayment(reservation);
  }, [openFinalPayment, pendingFinalPaymentId, reservations]);

  const getStatusClass = (status: ReservationStatus) => {
    switch (status) {
      case "DRAFT":
        return "bg-amber-50 text-amber-700 border-amber-200";
      case "PAYMENT_PENDING":
        return "bg-sky-50 text-sky-700 border-sky-200";
      case "CONFIRMED":
        return "bg-blue-50 text-blue-700 border-blue-200";
      case "CHECKED_IN":
        return "bg-emerald-50 text-emerald-700 border-emerald-200";
      case "CHECKED_OUT":
        return "bg-gray-50 text-gray-700 border-gray-200";
      case "CANCELLED":
        return "bg-rose-50 text-rose-700 border-rose-200";
      case "NO_SHOW":
        return "bg-orange-50 text-orange-700 border-orange-200";
      case "CANCELLATION_PENDING":
        return "bg-violet-50 text-violet-700 border-violet-200";
    }
  };

  const getStatusLabel = (status: "ALL" | ReservationStatus) => {
    const labels = locale === "vi"
      ? { ALL: "Tất cả", DRAFT: "Chờ xác nhận", PAYMENT_PENDING: "Chờ thanh toán", CONFIRMED: "Đã xác nhận", CANCELLATION_PENDING: "Chờ duyệt hủy", CANCELLED: "Đã hủy", CHECKED_IN: "Đang lưu trú", CHECKED_OUT: "Đã trả phòng", NO_SHOW: "Không đến" }
      : { ALL: "All", DRAFT: "Draft", PAYMENT_PENDING: "Payment pending", CONFIRMED: "Confirmed", CANCELLATION_PENDING: "Cancellation pending", CANCELLED: "Cancelled", CHECKED_IN: "Checked in", CHECKED_OUT: "Checked out", NO_SHOW: "No-show" };
    return labels[status];
  };

  const getAssignedRoomGroups = (reservation: ReservationItem): AssignedRoomGroup[] => {
    const assignedRooms = (reservation.rooms || []).filter((room) => Boolean(room.roomName));
    if (assignedRooms.length === 0) return [];

    const groupedAssignmentIds = new Set<number>();
    const groups = (reservation.roomTypes || []).flatMap((roomType) => {
      const roomsForType = assignedRooms.filter((room) => room.reservationRoomTypeId === roomType.id);
      const roomNames = Array.from(new Set(
        roomsForType.map((room) => room.roomName as string),
      )).sort((left, right) => left.localeCompare(right, undefined, { numeric: true }));
      if (roomNames.length === 0) return [];
      roomsForType.forEach((room) => groupedAssignmentIds.add(room.id));
      return [{
        key: `type-${roomType.id}`,
        label: localize(roomType.roomTypeName, roomType.roomTypeNameEn),
        roomNames,
      }];
    });

    const ungroupedRoomNames = Array.from(new Set(
      assignedRooms
        .filter((room) => !groupedAssignmentIds.has(room.id))
        .map((room) => room.roomName as string),
    )).sort((left, right) => left.localeCompare(right, undefined, { numeric: true }));
    if (ungroupedRoomNames.length > 0) {
      groups.push({
        key: "ungrouped",
        label: localize("Phòng đã gán", "Assigned rooms"),
        roomNames: ungroupedRoomNames,
      });
    }
    return groups;
  };

  const isPastCheckInDate = (checkIn: string) => {
    const planned = new Date(checkIn);
    const now = new Date();
    return new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
      > new Date(planned.getFullYear(), planned.getMonth(), planned.getDate()).getTime();
  };

  const refundPendingLabel = (reservation: ReservationItem) => {
    if (reservation.refundRoute === "CASH_AT_COUNTER") return localize("Chờ giao tiền mặt", "Cash handover pending");
    if (pendingRefundsByReservation.get(reservation.id)?.some(refund => refund.awaitingStaffConfirmation)) {
      return localize("Chờ hoàn tất hồ sơ hoàn tiền", "Refund receipt pending");
    }
    return localize("Chờ xử lý hoàn tiền", "Refund pending");
  };

  const refundReference = (refund: ManualRefundTarget) => {
    if (refund.reservationCode) return refund.reservationCode;
    if (refund.bookingId != null) return `${localize("Đơn", "Reservation")} #${refund.bookingId}`;
    return `${localize("Mã hoàn tiền", "Refund code")} ${refund.refundCode || refund.refundId}`;
  };

  const renderRefundItem = (refund: PendingRefund, showBookingActions: boolean) => {
    const expanded = showBookingActions && expandedRefundId === refund.refundId;
    const actionsId = `refund-booking-actions-${refund.refundId}`;
    const isManualTransfer = refund.refundChannel === "MANUAL_BANK_TRANSFER";
    const isCashAtCounter = refund.refundChannel === "CASH_AT_COUNTER";
    const hasSubmittedRecipient = refund.recipientStatus === "SUBMITTED"
      || refund.recipientStatus === "VERIFIED"
      || Boolean(refund.recipientAccountMasked);
    const waitingForCustomer = isManualTransfer
      && (refund.status === "AWAITING_CUSTOMER_INFO" || (Boolean(refund.recipientRequired) && !hasSubmittedRecipient));
    const unexpectedDebit = waitingForCustomer && refund.payoutReconciliationRequired;
    const canOpenManualDetails = isManualTransfer
      && !waitingForCustomer
      && (["READY_FOR_MANUAL_TRANSFER", "REQUESTED", "PROCESSING"].includes(refund.status) || (refund.debitHistory && refund.status==="FAILED"));
    const statusTone = refund.status === "FAILED"
      ? "bg-rose-100 text-rose-800"
      : refund.status === "MANUAL_REVIEW"
        ? "bg-violet-100 text-violet-800"
        : ["READY_FOR_MANUAL_TRANSFER", "REQUESTED", "PROCESSING"].includes(refund.status)
          ? "bg-sky-100 text-sky-800"
          : "bg-amber-100 text-amber-800";
    // These messages also come from existing records. Preserve any other operator or reconciliation note.
    const cashMessage = () => {
      switch (refund.message) {
        case "Chờ Staff/Admin giao tiền mặt và xác nhận đã giao tiền":
          return localize("Chờ nhân viên giao tiền mặt và xác nhận đã giao.", "Waiting for staff to hand over the cash and confirm.");
        case "Chờ Staff/Admin hoàn tiền mặt cho unmatched transfer":
          return localize("Chờ nhân viên hoàn tiền mặt cho khoản chuyển chưa khớp.", "Waiting for a cash refund of the unmatched transfer.");
        case "Đã tạo lại nghĩa vụ hoàn sau khi refund trước bị hủy":
          return localize("Đã lập lại khoản hoàn vì hồ sơ trước đã bị hủy.", "A replacement refund was created after the previous request was cancelled.");
        case "Đã kích hoạt lại nghĩa vụ hoàn tiền sau khi refund trước bị hủy":
          return localize("Đã mở lại khoản hoàn từng bị hủy.", "The cancelled refund has been reopened.");
        default:
          return refund.message || localize("Chờ giao tiền mặt và xác nhận phiếu nhận.", "Awaiting cash handover and receipt confirmation.");
      }
    };
    const statusLabel = refund.cancellationReceipt && !waitingForCustomer && !refund.payoutReconciliationRequired &&
      refund.verificationRequired && !refund.payoutStartedAt ? localize("Chờ xác minh người nhận","Recipient verification required")
      : unexpectedDebit ? localize("Cần kiểm tra tiền đã chuyển", "Check outgoing transfer") : refund.awaitingStaffConfirmation
      ? localize("Ngân hàng đã xác nhận tiền ra", "Bank debit confirmed")
      : localize(...(refundStatusLabels[refund.status] ?? refundStatusLabels.MANUAL_REVIEW));

    return (
      <article data-refund-id={refund.refundId} key={refund.refundId} className="rounded-xl border border-amber-200 bg-white p-4 shadow-sm">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="min-w-0">
            <p className="mb-2 break-words text-sm font-bold text-[#0F2A43]">{refundReference(refund)}</p>
            {refund.refundDetail?.role === "FINAL_SETTLER" && <p className="mb-2 break-words text-sm font-bold text-[#0F2A43]">
              {localize("Người nhận đã xác minh", "Verified recipient")} · {refund.refundDetail.recipientName} · #{refund.refundDetail.recipientId}
            </p>}
            {refund.cashClaimedBy && <p className="mb-2 break-words text-sm text-[#0F2A43]">
              {localize("Người phụ trách giao tiền", "Cash handover assigned to")} · {refund.cashClaimedBy}
            </p>}
            {refund.bookingId != null && refund.refundCode && (pendingRefundsByReservation.get(refund.bookingId)?.length ?? 0) > 1 && (
              <p className="mb-2 break-all text-xs text-[#66727C]">{localize("Mã hoàn tiền", "Refund code")} {refund.refundCode}</p>
            )}
            <div className="flex flex-wrap items-center gap-2">
              <span className={`rounded-full px-2 py-0.5 text-[10px] font-bold ${statusTone}`}>{statusLabel}</span>
              <span className="rounded-full bg-[#E5E9ED] px-2 py-0.5 text-[10px] font-bold text-[#465867] [.hotel-dark-mode_&]:text-[var(--hotel-muted)]">
                {isManualTransfer ? "QR" : localize("Tiền mặt", "Cash")}
              </span>
            </div>
            <p className="mt-2 text-sm font-semibold leading-5 text-[#66727C]">
              {isManualTransfer
                ? unexpectedDebit ? localize("Mở Hồ sơ hủy để kiểm tra giao dịch ngân hàng.", "Open the cancellation record to review the transfer.") : waitingForCustomer
                  ? localize("Chờ khách bổ sung tài khoản nhận tiền", "Waiting for customer bank details")
                  : [refund.recipientBankName || refund.recipientBankCode, refund.recipientAccountMasked].filter(Boolean).join(" · ") || localize("Thông tin người nhận đã được bảo vệ", "Recipient details are protected")
                : cashMessage()}
            </p>
          </div>
          <strong className="shrink-0 text-lg tabular-nums text-amber-800 [.hotel-dark-mode_&]:text-amber-200">{formatVND(refund.amount || 0)}</strong>
        </div>
        <div className="mt-4 flex flex-wrap justify-end gap-2">
          {showBookingActions && refund.bookingId != null && (
            <button type="button" aria-expanded={expanded} aria-controls={expanded ? actionsId : undefined}
              onClick={() => setExpandedRefundId(expanded ? null : refund.refundId)}
              className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-4 text-xs font-bold text-[#0F2A43] hover:bg-[#F1F0EA]">
              {localize("Xử lý đơn", "Reservation actions")}
            </button>
          )}
          {isManualTransfer ? (
            <button
              type="button"
              disabled={isActionLoading || !canOpenManualDetails}
              onClick={() => {
                setRefundReservationTarget(null);
                void openManualRefundDetails(refund);
              }}
              className="min-h-10 rounded-lg bg-[#0F2A43] px-4 text-xs font-bold text-white disabled:cursor-not-allowed disabled:opacity-50"
            >
              {refund.debitHistory || (refund.payoutReconciliationRequired && refund.cancellationReceipt) ? localize("Mở hồ sơ hoàn tiền","Open refund record") : unexpectedDebit ? localize("Chờ kiểm tra giao dịch", "Awaiting transfer review") : waitingForCustomer ? localize("Chờ khách bổ sung", "Awaiting customer") : refund.awaitingStaffConfirmation ? localize("Mở hồ sơ hoàn tiền", "Open refund record") : localize("Mở QR & theo dõi", "Open QR & track")}
            </button>
          ) : isCashAtCounter ? (
            <button type="button" disabled={!operatorScope || isActionLoading}
              onClick={() => {
                setRefundReservationTarget(null);
                setConfirmAction({ kind:"CASH_REFUND", refund });
              }} className="min-h-11 rounded-lg bg-[#0F2A43] px-4 py-2 text-sm font-bold text-white disabled:opacity-50">
              {refund.verificationRequired ? localize("Xác minh người nhận","Verify recipient") :
                refund.cashClaimedBy ? refund.mine ? localize("Tiếp tục xử lý","Resume handover")
                : localize("Xem khoản hoàn","View refund") : localize("Hoàn tiền mặt","Refund in cash")}
            </button>
          ) : (
            <span className="inline-flex min-h-10 items-center rounded-lg border border-amber-200 bg-amber-50 px-4 text-xs font-bold text-amber-800">
              {localize("Chờ cập nhật trạng thái", "Awaiting status update")}
            </span>
          )}
        </div>
        {expanded && refund.bookingId != null && (
          <div id={actionsId} className="mt-3 border-t border-[#0F2A43]/10 pt-3">
            <RefundBookingActions key={refund.bookingId} bookingId={refund.bookingId} booking={reservations.find(item => item.id === refund.bookingId)}>
              {booking => renderReservationActions(booking, false)}
            </RefundBookingActions>
          </div>
        )}
      </article>
    );
  };

  const rowStatus = (reservation: ReservationItem) => {
    if (reservation.cancellationRefundPending) return refundPendingLabel(reservation);
    if (reservation.rejectedByStaff) return localize("Đã từ chối", "Declined");
    if (reservation.status === "CHECKED_IN" && reservation.actualCheckOut) return localize("Đã trả hết căn · Chờ quyết toán", "All rooms departed · Awaiting settlement");
    return getStatusLabel(reservation.status);
  };

  const completedRefundActions = (reservation: ReservationItem) => {
    const records: (ReservationAction & { title: string; refundId: string })[] = [];
    const seen = new Set<string>();
    for (const refund of reservation.refunds ?? []) {
      const { refundId, channel, status, amount } = refund;
      if (!refundId || status !== "SUCCEEDED" || (channel !== "MANUAL_BANK_TRANSFER" && !refund.cancellationReceiptAvailable)) continue;
      // Equal amounts may belong to different payouts. De-duplicate only eligible records with the same ID.
      if (seen.has(refundId)) continue;
      seen.add(refundId);
      const openRecord = () => {
        setReservationAuditTarget(null);
        if (channel === "CASH_AT_COUNTER") {
          setConfirmAction({kind:"CASH_REFUND",preview:true,refund:{refundId,refundCode:refund.refundCode,
            refundChannel:channel,bookingId:reservation.id,reservationCode:reservation.reservationCode,amount,
            status,refundVersion:refund.refundVersion,transactionId:"",cancellationRefund:true}});
          return;
        }
        void openManualRefundDetails({ refundId, refundChannel: channel, bookingId: reservation.id, reservationCode: reservation.reservationCode, amount });
      };
      records.push({
        id: `receipt:${refundId}`, icon: "receipt", tone: "mint", wide: true,
        label: `${localize("Hồ sơ hoàn tiền", "Refund record")} · ${formatVND(amount)}`,
        refundId, title: refund.refundCode?.trim() || refundId, onClick: openRecord,
      });
    }
    if (records.length < 2) return records;

    // Compare the amount as shown, after excluding unavailable or repeated receipts.
    const groups = new Map<string, typeof records>();
    for (const record of records) {
      const group = groups.get(record.label);
      if (group) group.push(record);
      else groups.set(record.label, [record]);
    }
    for (const group of groups.values()) {
      if (group.length < 2) continue;
      const codes = group.map(record => record.title);
      // Fall back to the unique refund IDs if the API supplied the same code twice.
      const refs = new Set(codes).size === group.length ? codes : group.map(record => record.refundId);
      const short = refs.map(code => code.length > 9 ? `…${code.slice(-6)}` : code);
      const labels = new Set(short).size === group.length ? short : refs;
      group.forEach((record, index) => { record.label += ` · ${labels[index]}`; });
    }
    return records;
  };

  const renderReservationActions = (reservation: ReservationItem, showRefundList = true) => {
    const actions: ReservationAction[] = [];
    const reservationRefunds = pendingRefundsByReservation.get(reservation.id) || [];
    const cancellationRefundPending = Boolean(reservation.cancellationRefundPending);
    const hasActiveRoomHold = Boolean(reservation.roomTypes?.some(
      (roomType) => roomType.roomHold?.status === "ACTIVE",
    ));
    const cancellationRequested = reservation.status === "CANCELLATION_PENDING" && !cancellationRefundPending;

    if (showRefundList && reservationRefunds.length > 0) {
      actions.push({
        id: "pending-refunds", icon: "money", tone: "amber", wide: true,
        label: `${localize("Xử lý hoàn tiền", "Process refund")} (${reservationRefunds.length})`,
        onClick: () => setRefundReservationTarget(reservation),
      });
    }
    if (reservation.status === "CANCELLED" || cancellationRefundPending || operations.history.includes(reservation.id)
      || reservation.refunds?.some(r => r.needsPayoutReview || r.verifiedUnpaid)) {
      actions.push({
        id: "cancellation-record", icon: "folder", tone: cancellationRefundPending ? "rose" : "purple", wide: cancellationRefundPending,
        label: cancellationRefundPending ? "Chốt hủy đặt phòng" : "Hồ sơ hủy",
        onClick: () => setRecoveryTarget(reservation),
      });
    }
    actions.push(...completedRefundActions(reservation));
    if (hasActiveRoomHold) {
      actions.push({
        id: "release-hold", icon: "room", tone: "amber", wide: true, disabled: isActionLoading,
        label: localize("Nhả giữ phòng", "Release hold"), onClick: () => openRoomHoldRelease(reservation),
      });
    }
    if (reservation.status === "DRAFT" && !cancellationRefundPending) {
      actions.push({
        id: "confirm", icon: "confirm", tone: "green", wide: true,
        label: localize("Xác nhận", "Confirm"),
        onClick: () => setConfirmAction({ kind: "CONFIRM_RESERVATION", reservation }),
      });
    }
    if (cancellationRequested) {
      actions.push({
        id: "refund-cancellation", icon: "money", tone: "amber", wide: true, disabled: isActionLoading,
        label: localize("Hủy & hoàn tiền", "Cancel & refund"),
        onClick: () => handleCancellationDecision(reservation, "approve_refund"),
      });
    }
    if (reservation.status === "CONFIRMED" && !cancellationRefundPending && !isPastCheckInDate(reservation.checkIn)) {
      actions.push({
        id: "check-in", icon: "checkIn", tone: "navy", wide: true,
        label: localize("Nhận phòng", "Check in"), onClick: () => openCheckIn(reservation),
      });
    }
    if (reservation.status === "CHECKED_IN") {
      actions.push({
        id: "check-out", icon: "checkOut", tone: "navy", wide: true,
        label: localize("Đối soát & trả phòng", "Settle & check out"),
        onClick: () => { setStayStart(undefined); void openFinalPayment(reservation); },
      });
    }
    if ((reservation.status === "CONFIRMED" || reservation.status === "CHECKED_IN")
      && reservation.pricingVersion === "MOTEL_PACKAGE_V2" && !reservation.actualCheckOut && !cancellationRefundPending) {
      actions.push({
        id: "extend", icon: "extend", tone: "sky", disabled: isActionLoading,
        label: localize("Gia hạn", "Extend stay"), onClick: () => setStayAction({ stay: reservation, mode: "extend" }),
      });
    }
    if ((reservation.status === "CONFIRMED" || reservation.status === "CHECKED_IN") && !cancellationRefundPending) {
      const count = reservation.services?.filter(service => service.status !== "CANCELLED").length ?? 0;
      const label = localize("Chọn dịch vụ", "Select services") + (count ? ` (${count})` : "");
      actions.push({
        id: "services", icon: "services", tone: "sky", wide: label.length > 18,
        label, onClick: () => setServiceReservationTarget(reservation),
      });
    }
    if (reservation.status === "DRAFT" && !cancellationRefundPending) {
      actions.push({
        id: "reject-draft", icon: "decline", tone: "rose", wide: true, disabled: isActionLoading,
        label: localize("Từ chối xác nhận", "Decline booking"), onClick: () => setStayAction({ stay: reservation, mode: "reject" }),
      });
    }
    if ((reservation.status === "DRAFT" || reservation.status === "CONFIRMED") && !cancellationRefundPending) {
      actions.push({
        id: "cancel", icon: "cancel", tone: "rose", disabled: isActionLoading,
        label: localize("Hủy đơn", "Cancel"), onClick: () => openStaffCancel(reservation),
      });
    }
    if (cancellationRequested) {
      actions.push({
        id: "approve-cancellation", icon: "cancel", tone: "rose", wide: true, disabled: isActionLoading,
        label: localize("Hủy không hoàn", "Cancel without refund"),
        onClick: () => setConfirmAction({ kind: "CANCELLATION_DECISION", reservation, decision: "approve_no_refund" }),
      }, {
        id: "reject-cancellation", icon: "decline", tone: "slate", disabled: isActionLoading,
        label: localize("Từ chối hủy", "Reject"),
        onClick: () => setConfirmAction({ kind: "CANCELLATION_DECISION", reservation, decision: "reject" }),
      });
    }
    if (reservation.status === "CONFIRMED" && !cancellationRefundPending && reservation.noShowEligible) {
      actions.push({
        id: "no-show", icon: "calendar", tone: "amber", wide: true, disabled: isActionLoading,
        label: localize("Không đến", "No-show"), onClick: () => setConfirmAction({ kind: "NO_SHOW", reservation }),
      });
    }
    if (reservation.status === "CHECKED_OUT") {
      actions.push({
        id: "invoice", icon: "print", tone: "azure", disabled: isActionLoading,
        label: localize("In hóa đơn", "Print invoice"),
        onClick: event => setInvoiceRequest({ id: reservation.id, trigger: event.currentTarget }),
      });
    }
    if (isAdmin) {
      actions.push({
        id: "history", icon: "history", tone: "sand", disabled: isActionLoading,
        label: localize("Lịch sử", "Activity"), onClick: () => void openReservationAudit(reservation),
      });
    }

    // The refund queue has its own focus target. Pair only the table and card for the same booking.
    return <ReservationActions actions={actions} reservationId={showRefundList ? reservation.id : undefined} />;
  };

  const renderActualTimes = (reservation: ReservationItem) => (
    <>
      {reservation.actualCheckIn && <p className="mt-1 font-semibold text-emerald-700 [.hotel-dark-mode_&]:text-emerald-300">{localize("Nhận thực tế", "Actual check-in")}: {formatDate(reservation.actualCheckIn)}</p>}
      {reservation.actualCheckOut && <p className="font-semibold text-blue-700 [.hotel-dark-mode_&]:text-blue-300">{localize("Trả thực tế", "Actual check-out")}: {formatDate(reservation.actualCheckOut)}</p>}
    </>
  );

  // Use the list's width, including when the operator collapses the sidebar.
  const renderReservationCard = (reservation: ReservationItem) => {
    const total = Number(reservation.projectedTotalAmount ?? reservation.actualTotalAmount ?? reservation.totalAmount ?? 0);
    const committed = Number(reservation.plannedTotalAmount ?? reservation.totalAmount ?? 0);
    const linked = reservation.reservationCode === linkedReservationCode;
    const roomTypes = reservation.roomTypes?.map(roomType =>
      `${localize(roomType.roomTypeName, roomType.roomTypeNameEn)} × ${roomType.quantity}`
    ).join(" · ");

    return (
      <article key={reservation.id}
        className={`p-4 text-xs text-[#0F2A43] [overflow-wrap:anywhere] @min-[640px]/list:rounded-xl @min-[640px]/list:border @min-[640px]/list:border-[#0F2A43]/10 @min-[640px]/list:px-5 ${linked ? linkedReservationClass : "bg-white"}`}>
        <div className="grid grid-cols-1 gap-4 @min-[640px]/list:grid-cols-2 @min-[860px]/list:grid-cols-[1.05fr_1fr_1.2fr_1fr]">
          <div data-keep-clear-corner className="flex flex-wrap items-start justify-between gap-2 @min-[640px]/list:flex-col @min-[640px]/list:justify-start">
            <div>
              <p className="text-base font-bold @min-[640px]/list:text-[15px]">{reservation.customerName || localize("Chưa có tên khách", "Unnamed customer")}</p>
              <p className="mt-1 font-mono font-bold @min-[640px]/list:font-sans @min-[640px]/list:font-normal @min-[640px]/list:text-[#66727C] [.hotel-dark-mode_&]:text-[#C1CBD2]">
                {reservation.reservationCode || `#${reservation.id}`}
                <span className="font-sans"> · {reservation.guestCount} {localize("khách", "guests")}</span>
              </p>
            </div>
            <span className={`inline-flex max-w-full rounded-lg border px-2.5 py-1 text-[11px] font-bold ${reservation.cancellationRefundPending ? "border-amber-200 bg-amber-50 text-amber-800" : getStatusClass(reservation.status)}`}>
              {rowStatus(reservation)}
            </span>
          </div>
          <div data-keep-clear-corner className="order-2 min-w-0 w-fit max-w-full @min-[640px]/list:order-none">
            <p className="hidden items-center gap-1.5 font-semibold text-[#66727C] @min-[640px]/list:flex">
              <ReservationIcon name="room" />{localize("Phòng", "Rooms")}
            </p>
            <p className="text-[#66727C] @min-[640px]/list:hidden">{localize("Loại phòng", "Room types")}</p>
            <p className="mt-1 font-semibold @min-[640px]/list:text-[13px]">{roomTypes || "—"}</p>
            <p className="mt-3 text-[#66727C] @min-[640px]/list:hidden">{localize("Phòng ở", "Assigned rooms")}</p>
            <div className="mt-1">
              <AssignedRoomDisplay
                groups={getAssignedRoomGroups(reservation)}
                emptyLabel={localize("Chưa gán phòng", "Not assigned")}
                singleTypeListed={reservation.roomTypes?.length === 1}
              />
            </div>
          </div>
          <div data-keep-clear-corner className="order-1 w-fit max-w-full @min-[640px]/list:order-none">
            <p className="flex items-center gap-1.5 text-[#66727C] @min-[640px]/list:font-semibold">
              <span className="hidden @min-[640px]/list:inline"><ReservationIcon name="calendar" /></span>
              {localize("Thời gian dự kiến", "Planned stay")}
            </p>
            <div className="mt-1 font-semibold tabular-nums @min-[640px]/list:space-y-1 @min-[640px]/list:text-[13px]">
              <p className="inline @min-[640px]/list:block"><span className="mr-2 hidden font-normal text-[#66727C] @min-[640px]/list:inline">{localize("Nhận", "In")}</span>{formatDate(reservation.checkIn)}</p>
              <span className="@min-[640px]/list:hidden"> → </span>
              <p className="inline @min-[640px]/list:block"><span className="mr-2 hidden font-normal text-[#66727C] @min-[640px]/list:inline">{localize("Trả", "Out")}</span>{formatDate(reservation.checkOut)}</p>
            </div>
            {renderActualTimes(reservation)}
          </div>
          <div data-keep-clear-corner className="order-3 @min-[640px]/list:order-none">
            <p className="mb-1 hidden items-center gap-1.5 font-semibold text-[#66727C] @min-[640px]/list:flex">
              <ReservationIcon name="money" />{localize("Thanh toán", "Payment")}
            </p>
            <dl className="grid grid-cols-2 gap-x-4 gap-y-1 tabular-nums @min-[640px]/list:grid-cols-1">
              <div className="@min-[640px]/list:flex @min-[640px]/list:flex-wrap @min-[640px]/list:justify-between @min-[640px]/list:gap-x-1">
                <dt className="text-[#66727C]">{localize("Tổng hiện tại", "Current total")}</dt>
                <dd className="mt-1 font-bold @min-[640px]/list:mt-0 @min-[640px]/list:text-sm">{formatVND(total)}</dd>
                {total !== committed && <dd className="mt-1 w-full text-[11px] font-semibold text-[#66727C]">{localize("Cam kết", "Committed")}: {formatVND(committed)}</dd>}
                {reservation.status === "CHECKED_IN" && reservation.projectedTotalAmount != null && (
                  <dd className="w-full text-[11px] font-semibold text-[#80632F] [.hotel-dark-mode_&]:text-amber-200">{localize("Tạm tính hiện tại", "Current projection")}</dd>
                )}
              </div>
              <div className="@min-[640px]/list:flex @min-[640px]/list:flex-wrap @min-[640px]/list:justify-between @min-[640px]/list:gap-x-1">
                <dt className="text-[#66727C]">{localize("Đã thanh toán", "Paid")}</dt>
                <dd className="mt-1 font-semibold text-emerald-700 [.hotel-dark-mode_&]:text-emerald-300 @min-[640px]/list:mt-0 @min-[640px]/list:text-[13px]">{formatVND(Number(reservation.paidAmount || 0))}</dd>
              </div>
            </dl>
          </div>
        </div>
        <div className="mt-4 border-t border-[#0F2A43]/10 pt-3 not-has-[button]:hidden">{renderReservationActions(reservation)}</div>
      </article>
    );
  };

  const checkInModalWidth = checkInDrafts.length <= 1
    ? "max-w-2xl"
    : checkInDrafts.length <= 2
      ? "max-w-4xl"
      : "max-w-6xl";
  const checkInGridColumns = checkInDrafts.length <= 1 ? "grid-cols-1" : "lg:grid-cols-2";

  return (
    // Allow for the 4.5rem sticky mobile header and the keyboard focus outline.
    <div className="ops-page mx-auto w-full max-w-[1600px] space-y-6 px-4 pt-4 pb-[calc(4rem+env(safe-area-inset-bottom))] max-md:[&_:focus-visible]:scroll-mt-20 sm:px-6 sm:pt-6 lg:px-8 lg:pt-8">
      <div className="flex flex-col gap-4 border-b border-[#0F2A43]/5 pb-5 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <p className="text-xs font-bold uppercase tracking-[0.25em] text-[#80632F] [.hotel-dark-mode_&]:text-[#E3C88F]">{localize("Vận hành lễ tân", "Front desk operations")}</p>
          <h1 className="mt-2 text-3xl font-bold leading-tight tracking-tight text-[#0F2A43]">{localize("Quản lý đặt phòng", "Reservation management")}</h1>
          <p className="mt-1.5 text-sm font-semibold text-[#465867] [.hotel-dark-mode_&]:text-[var(--hotel-muted)]">{localize("Xác nhận, nhận phòng, thanh toán và trả phòng theo dữ liệu backend.", "Confirm, check in, settle payments and check out using backend data.")}</p>
        </div>
        <button
          type="button"
          onClick={() => void Promise.all([
            loadReservations(),
            loadPendingRefunds(),
            loadSePayReviewEvents(),
          ])}
          className="self-start rounded-xl border border-[#0F2A43]/10 bg-white px-5 py-2.5 text-sm font-bold text-[#0F2A43] shadow-sm transition hover:border-[#B8944F] hover:bg-[#FBFAF6] hover:shadow-md active:scale-[0.98]"
        >
          {localize("Làm mới dữ liệu", "Refresh data")}
        </button>
      </div>

      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        {(locale === "vi" ? [
          ["Tổng số", stats.total], ["Chờ xác nhận", stats.draft], ["Đã xác nhận", stats.confirmed], ["Đang lưu trú", stats.checkedIn],
        ] : [
          ["Total", stats.total], ["Draft", stats.draft], ["Confirmed", stats.confirmed], ["Checked in", stats.checkedIn],
        ]).map(([label, value]) => (
          <div key={label} className="rounded-xl border border-[#0F2A43]/10 bg-white p-4">
            <p className="text-xs font-semibold text-[#66727C]">{label}</p>
            <p className="mt-2 text-3xl font-bold tabular-nums text-[#0F2A43]">{value}</p>
          </div>
        ))}
      </div>

      <div className="flex flex-col gap-4 rounded-xl border border-[#0F2A43]/10 bg-[#E5E9ED] p-5 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <p className="text-lg font-bold text-[#0F2A43]">{localize("Khách walk-in tại quầy", "Front desk walk-in")}</p>
          <p className="mt-1 text-sm font-medium text-[#465867] [.hotel-dark-mode_&]:text-[var(--hotel-muted)]">{localize("Tạo đơn, gán phòng trống sạch và nhận phòng trong một thao tác.", "Create a reservation, assign clean available rooms and check in in one flow.")}</p>
        </div>
        <button type="button" onClick={() => openWalkInModal()} className="min-h-11 shrink-0 rounded-lg bg-[#0F2A43] px-5 text-sm font-bold text-white hover:bg-[#091E30]">
          {localize("Đặt phòng & nhận phòng", "Reserve & check in")}
        </button>
      </div>

      <SePayReviewQueue queue={reviewQueue} isAdmin={isAdmin} isActionLoading={isActionLoading} openSePayAction={openSePayAction} />

      {refundQueueLoadFailed && (
        <div role="status" className="flex flex-wrap items-center justify-between gap-3 rounded-xl bg-amber-50 px-4 py-2 text-sm text-amber-900">
          <span>{pendingRefunds.length > 0
            ? localize("Chưa cập nhật được danh sách hoàn tiền. Đang hiển thị kết quả lần tải trước.", "Could not refresh refunds. Showing the last available list.")
            : localize("Chưa tải được danh sách hoàn tiền.", "Could not load refunds.")}</span>
          <button type="button" onClick={() => void loadPendingRefunds()} className="min-h-11 rounded-lg px-3 font-bold underline">{localize("Thử lại", "Retry")}</button>
        </div>
      )}
      {pendingRefunds.length > 0 && (
        <section data-keep-clear-corner className="rounded-xl border border-violet-200 bg-violet-50/60 p-5 [.hotel-dark-mode_&]:border-violet-300/40 [.hotel-dark-mode_&]:bg-[var(--ops-surface-muted)]" aria-labelledby="pending-refunds-title">
          <div className="mb-4 flex flex-wrap items-end justify-between gap-3">
            <h2 id="pending-refunds-title" className="text-lg font-bold text-[#0F2A43]">{localize("Xử lý đơn hoàn tiền", "Refunds to process")}</h2>
            <span className="rounded-full bg-violet-100 px-3 py-1 text-xs font-bold text-violet-800">{localize(`${pendingRefunds.length} khoản`, `${pendingRefunds.length} ${pendingRefunds.length === 1 ? "refund" : "refunds"}`)}</span>
          </div>
          <div className="grid gap-3 lg:grid-cols-2">{pendingRefunds.map(refund => renderRefundItem(refund, true))}</div>
        </section>
      )}

      <DashboardFilterPanel
        className="[&_footer_p]:text-[#465867] [&_footer_p_span]:text-inherit [.hotel-dark-mode_&_footer_p]:text-[var(--hotel-muted)] [.hotel-dark-mode_&_footer_strong]:text-[#E3C88F]"
        title={localize("Bộ lọc đơn đặt phòng", "Reservation filters")}
        description={localize("Tìm theo khách hàng, trạng thái thanh toán và ngày sử dụng phòng", "Search by guest, payment status and stay date")}
        resultCount={filteredReservations.length}
        resultLabel={localize("đơn phù hợp", "matching reservations")}
        resultNote={localize("nhóm theo kỳ lưu trú, ưu tiên việc cần xử lý trong từng nhóm", "grouped by stay period and prioritized within each group")}
        hasActiveFilters={Boolean(searchQuery || selectedStatus !== "ALL" || paymentFilter !== "ALL" || stayDate || timeScope !== "ALL" || serviceQueueOnly)}
        activeFilterCount={Number(Boolean(searchQuery)) + Number(selectedStatus !== "ALL") + Number(paymentFilter !== "ALL") + Number(Boolean(stayDate)) + Number(timeScope !== "ALL") + Number(serviceQueueOnly)}
        activeFilterLabel={localize("bộ lọc đang dùng", "active filters")}
        onReset={() => {
          setSearchQuery("");
          setLinkedReservationCode("");
          setSelectedStatus("ALL");
          setPaymentFilter("ALL");
          setStayDate("");
          setTimeScope("ALL");
          setServiceQueueOnly(false);
        }}
        resetLabel={localize("Xóa toàn bộ bộ lọc", "Clear all filters")}
        actions={(
          <>
            <FilterQuickButton active={serviceQueueOnly} onClick={() => setServiceQueueOnly((current) => !current)}>
              {localize("Dịch vụ chờ phục vụ", "Services awaiting fulfilment")}
            </FilterQuickButton>
            <FilterQuickButton active={stayDate === todayDate().slice(0, 10)} onClick={() => {
              setTimeScope("ALL");
              setStayDate((current) => current === todayDate().slice(0, 10) ? "" : todayDate().slice(0, 10));
            }}>
              {localize("Hôm nay", "Today")}
            </FilterQuickButton>
            <FilterQuickButton active={stayDate === tomorrowDate().slice(0, 10)} onClick={() => {
              setTimeScope("ALL");
              setStayDate((current) => current === tomorrowDate().slice(0, 10) ? "" : tomorrowDate().slice(0, 10));
            }}>
              {localize("Ngày mai", "Tomorrow")}
            </FilterQuickButton>
          </>
        )}
      >
        <DashboardSearchField
          id="reservation-search"
          label={localize("Tìm kiếm", "Search")}
          value={searchQuery}
          onChange={(value) => {
            setSearchQuery(value);
            if (value.trim().toLowerCase() !== linkedReservationCode.toLowerCase()) {
              setLinkedReservationCode("");
            }
          }}
          placeholder={localize("Mã đơn, tên khách hoặc ID...", "Reservation code, guest name or ID...")}
          clearLabel={localize("Xóa từ khóa", "Clear search")}
        />
        <div data-keep-clear-on-mobile className="grid gap-4 md:grid-cols-2 xl:grid-cols-5">
          <DashboardSelectField
            id="reservation-status"
            label={localize("Trạng thái đơn", "Reservation status")}
            value={selectedStatus}
            onChange={(event) => setSelectedStatus(event.target.value as "ALL" | ReservationStatus)}
          >
            {(["ALL", "DRAFT", "PAYMENT_PENDING", "CONFIRMED", "CANCELLATION_PENDING", "CHECKED_IN", "CHECKED_OUT", "NO_SHOW", "CANCELLED"] as const).map((status) => (
              <option key={status} value={status}>{getStatusLabel(status)}</option>
            ))}
          </DashboardSelectField>
          <DashboardSelectField id="reservation-operations" label={localize("Hủy và hoàn tiền", "Cancellations and refunds")} value={operationsFilter} onChange={event => setOperationsFilter(event.target.value)}>
            <option value="ALL">Tất cả</option><option value="LEGACY">Đơn cũ cần chốt hủy</option><option value="WAITING">Chờ thông tin khách</option>
            <option value="PAUSED">Tạm đóng</option>
            <option value="READY">Chờ hoàn tiền</option><option value="RESTORE">Chờ duyệt khôi phục</option><option value="CONTACT">Quá hạn cần liên hệ</option>
          </DashboardSelectField>
          <DashboardSelectField
            id="reservation-payment"
            label={localize("Thanh toán", "Payment")}
            value={paymentFilter}
            onChange={(event) => setPaymentFilter(event.target.value as PaymentFilter)}
          >
            <option value="ALL">{localize("Tất cả", "All")}</option>
            <option value="UNPAID">{localize("Chưa thanh toán", "Unpaid")}</option>
            <option value="PARTIAL">{localize("Đã thanh toán một phần", "Partially paid")}</option>
            <option value="PAID">{localize("Đã thanh toán đủ", "Paid in full")}</option>
          </DashboardSelectField>
          <DashboardSelectField
            id="reservation-time-scope"
            label={localize("Phạm vi lưu trú", "Stay period")}
            value={timeScope}
            onChange={(event) => {
              const nextScope = event.target.value as DashboardTimeScope;
              setTimeScope(nextScope);
              if (nextScope !== "ALL") setStayDate("");
            }}
          >
            <option value="ALL">{localize("Tất cả thời gian", "All time")}</option>
            <option value="TODAY">{localize("Hôm nay", "Today")}</option>
            <option value="WEEK">{localize("Tuần này", "This week")}</option>
            <option value="MONTH">{localize("Tháng này", "This month")}</option>
          </DashboardSelectField>
          <div>
            <label htmlFor="reservation-stay-date" className="mb-2 block text-xs font-bold text-[#66727C]">{localize("Ngày sử dụng", "Stay date")}</label>
            <input
              id="reservation-stay-date"
              type="date"
              value={stayDate}
              onChange={(event) => {
                setStayDate(event.target.value);
                if (event.target.value) setTimeScope("ALL");
              }}
              className="min-h-11 w-full rounded-lg border border-[#0F2A43]/18 bg-white px-3 py-2.5 text-sm font-semibold text-[#27445F] outline-none transition hover:border-[#0F2A43]/30 focus:border-[#B8944F] focus:ring-2 focus:ring-[#B8944F]/20"
            />
          </div>
        </div>
      </DashboardFilterPanel>

      <section className="@container/list overflow-hidden rounded-xl border border-[#0F2A43]/10 bg-white" aria-labelledby="reservation-list-title">

        <div className="flex flex-col gap-2 border-b border-[#0F2A43]/10 px-4 py-3 sm:flex-row sm:items-center sm:justify-between [.hotel-dark-mode_&_button[aria-pressed=false]]:text-[#C1CBD2] [.hotel-dark-mode_&_button[aria-pressed=false]:hover]:bg-white/10">
          <div><h2 id="reservation-list-title" tabIndex={-1} className="font-bold text-[#0F2A43]">{localize("Danh sách đặt phòng", "Reservation list")}</h2><p className="mt-0.5 text-xs text-[#66727C]">{filteredReservations.length} {localize("kết quả", "results")}</p></div>
          <DashboardTimeGroupingControl
            value={timeGrouping}
            onChange={setTimeGrouping}
            title={localize("Nhóm theo ngày nhận phòng", "Group by arrival")}
            ariaLabel={localize("Nhóm danh sách đặt phòng theo ngày nhận phòng", "Group reservations by arrival date")}
            labels={{ day: localize("Ngày", "Day"), week: localize("Tuần", "Week"), month: localize("Tháng", "Month") }}
          />
        </div>

        {isLoading ? (
          <div className="space-y-3 p-4" role="status" aria-label={localize("Đang tải đặt phòng", "Loading reservations")}>{[1, 2, 3].map((item) => <div key={item} className="h-20 animate-pulse rounded-lg bg-[#F1F0EA]" />)}</div>
        ) : filteredReservations.length === 0 ? (
          <div className="px-6 py-14 text-center"><p className="font-bold text-[#0F2A43]">{localize("Không có đặt phòng phù hợp", "No matching reservations")}</p><p className="mt-2 text-sm text-[#66727C]">{localize("Thử thay đổi từ khóa hoặc bộ lọc trạng thái.", "Try a different keyword or status filter.")}</p></div>
        ) : (
          <>
          <div className="hidden @min-[1240px]/list:block">
            <table className="w-full table-fixed text-left text-sm [overflow-wrap:anywhere]">
              <thead className="sticky top-0 bg-[#F1F0EA] text-xs font-bold [&_th]:text-[#465867] [.hotel-dark-mode_&_th]:text-[var(--hotel-muted)]">
                <tr>
                  <th scope="col" className="w-[16%] px-5 py-3">{localize("Đơn & khách hàng", "Reservation & customer")}</th>
                  <th scope="col" className="px-5 py-3">{localize("Lưu trú & phòng", "Stay & rooms")}</th>
                  <th scope="col" className="w-[15%] px-4 py-3">{localize("Phòng ở", "Assigned rooms")}</th>
                  <th scope="col" className="w-[16%] px-5 py-3 text-right">{localize("Thanh toán", "Payment")}</th>
                  <th scope="col" className="w-[13%] px-4 py-3">{localize("Trạng thái", "Status")}</th>
                  <th scope="col" className="w-[328px] px-5 py-3 text-center">{localize("Hành động tiếp theo", "Next action")}</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#0F2A43]/5">
                {timeGroupedReservations.map((timeGroup) => (
                  <React.Fragment key={timeGroup.key}>
                    <tr className="bg-[#EAE2D2]/70 [.hotel-dark-mode_&]:bg-[var(--hotel-canvas)]">
                      <th colSpan={6} scope="rowgroup" className="px-5 py-2 text-left">
                        <span className={timeGroupLabelClass}>{timeGroupLabel(timeGroup)}</span>
                        <span className="ml-2 text-[11px] font-semibold text-[#465867] [.hotel-dark-mode_&]:text-[var(--hotel-muted)]">· {timeGroup.items.length} {localize("đơn", "reservations")}</span>
                      </th>
                    </tr>
                {timeGroup.items.map((reservation) => (
                  <tr key={reservation.id} className={`align-top transition ${reservation.reservationCode === linkedReservationCode ? linkedReservationClass : "hover:bg-[#F1F0EA]/70 [.hotel-dark-mode_&]:hover:bg-white/5"}`}>
                    <td className="px-5 py-4">
                      <p className="font-bold text-[#0F2A43]">{reservation.customerName || localize("Chưa có tên khách", "Unnamed customer")}</p>
                      <p className="mt-1 font-mono text-xs font-bold text-[#0F2A43]">{reservation.reservationCode || `#${reservation.id}`}</p>
                      <p className="mt-1 text-xs text-[#66727C]">{reservation.guestCount} {localize("khách", "guests")}</p>
                    </td>
                    <td className="px-5 py-4 text-xs text-[#66727C]">
                      <p className="font-semibold text-[#0F2A43]">{formatDate(reservation.checkIn)} <span className="mx-1 text-[#A39B92]">→</span> {formatDate(reservation.checkOut)}</p>
                      <p className="mt-1.5 max-w-md leading-5">{(reservation.roomTypes || []).length ? reservation.roomTypes?.map((roomType) => `${localize(roomType.roomTypeName, roomType.roomTypeNameEn)} × ${roomType.quantity}`).join(" · ") : localize("Chưa có thông tin loại phòng", "No room type information")}</p>
                      {renderActualTimes(reservation)}
                    </td>
                    <td className="px-4 py-4">
                      <AssignedRoomDisplay
                        groups={getAssignedRoomGroups(reservation)}
                        emptyLabel={localize("Chưa gán phòng", "Not assigned")}
                      />
                    </td>
                    <td className="px-5 py-4 text-right tabular-nums">
                      <p className="font-bold text-[#0F2A43]">{formatVND(Number(reservation.projectedTotalAmount ?? reservation.actualTotalAmount ?? reservation.totalAmount ?? 0))}</p>
                      {Number(reservation.projectedTotalAmount ?? reservation.actualTotalAmount ?? reservation.totalAmount ?? 0) !== Number(reservation.plannedTotalAmount ?? reservation.totalAmount ?? 0) && (
                        <p className="mt-1 text-[11px] font-semibold text-[#66727C]">{localize("Cam kết", "Committed")}: {formatVND(Number(reservation.plannedTotalAmount ?? reservation.totalAmount ?? 0))}</p>
                      )}
                      {reservation.status === "CHECKED_IN" && reservation.projectedTotalAmount != null && (
                        <p className="mt-1 text-[10px] font-bold uppercase tracking-[0.08em] text-[#80632F] [.hotel-dark-mode_&]:text-amber-200">{localize("Tạm tính hiện tại", "Current projection")}</p>
                      )}
                      <p className="mt-1 text-xs font-semibold text-emerald-700 [.hotel-dark-mode_&]:text-emerald-300">{localize("Đã trả", "Paid")}: {formatVND(Number(reservation.paidAmount || 0))}</p>
                    </td>
                    <td className="px-4 py-4">
                      <span className={`inline-flex rounded-lg border px-2.5 py-1 text-xs font-bold ${reservation.cancellationRefundPending ? "border-amber-200 bg-amber-50 text-amber-800" : getStatusClass(reservation.status)}`}>{rowStatus(reservation)}</span>
                    </td>
                    <td className="px-5 py-4">{renderReservationActions(reservation)}</td>
                  </tr>
                ))}
                  </React.Fragment>
                ))}
              </tbody>
            </table>
          </div>
          <div className="@min-[1240px]/list:hidden">
            {timeGroupedReservations.map((timeGroup) => (
              <section key={timeGroup.key} aria-labelledby={`reservation-time-group-${timeGroup.key}`}>
                <div className="flex items-center justify-between border-y border-[#0F2A43]/8 bg-[#EAE2D2]/70 px-4 py-2 [.hotel-dark-mode_&]:bg-[var(--hotel-canvas)]">
                  <h3 id={`reservation-time-group-${timeGroup.key}`} className={timeGroupLabelClass}>{timeGroupLabel(timeGroup)}</h3>
                  <span className="text-[11px] font-semibold text-[#465867] [.hotel-dark-mode_&]:text-[var(--hotel-muted)]">{timeGroup.items.length}</span>
                </div>
                <div className="divide-y divide-[#0F2A43]/10 @min-[640px]/list:space-y-3 @min-[640px]/list:divide-none @min-[640px]/list:bg-[var(--hotel-canvas)] @min-[640px]/list:p-3">
                  {timeGroup.items.map(renderReservationCard)}
                </div>
              </section>
            ))}
          </div>
          </>
        )}
      </section>

      {stayAction && <StayActionModal key={stayAction.stay.id} {...stayAction} onClose={() => { setStayAction(null); void loadReservations(); }}
        onComplete={message => { setStayAction(null); showToast(message, "success"); void loadReservations(); }} />}

      <ViewportModal
        open={Boolean(refundReservationTarget)}
        onClose={() => setRefundReservationTarget(null)}
        labelledBy="reservation-refunds-title"
        busy={isActionLoading}
        panelClassName="max-w-2xl"
        testId="reservation-refunds-modal"
      >
        {refundReservationTarget && (
          <>
            <header className="border-b border-[#0F2A43]/10 bg-[#FBFAF6] px-5 py-4 sm:px-6">
              <div className="flex items-start justify-between gap-4">
                <div>
                  <p className="text-xs font-bold uppercase tracking-[0.16em] text-amber-700">{localize("Nghĩa vụ tài chính của đơn", "Reservation financial obligation")}</p>
                  <h2 id="reservation-refunds-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Xử lý hoàn tiền", "Process refund")} · {refundReservationTarget.reservationCode}</h2>
                  <p className="mt-1 text-sm leading-5 text-[#66727C]">{localize("Chỉ xác nhận sau khi tiền đã được giao hoặc ngân hàng/provider xác nhận thành công.", "Confirm only after cash was handed over or the bank/provider confirmed success.")}</p>
                </div>
                <button type="button" onClick={() => setRefundReservationTarget(null)} aria-label={localize("Đóng", "Close")} className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full border border-[#0F2A43]/15 text-lg font-bold text-[#0F2A43] hover:bg-white">×</button>
              </div>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 space-y-3 overflow-y-auto bg-amber-50/40 p-4 sm:p-6">
              {(pendingRefundsByReservation.get(refundReservationTarget.id) || []).map(refund => renderRefundItem(refund, false))}
              {(pendingRefundsByReservation.get(refundReservationTarget.id) || []).length === 0 && (
                <p className="rounded-xl border border-emerald-200 bg-emerald-50 p-4 text-sm font-semibold text-emerald-800">{localize("Đơn không còn khoản hoàn chờ xử lý.", "This reservation has no remaining refund to process.")}</p>
              )}
            </div>
          </>
        )}
      </ViewportModal>

      <ViewportModal open={Boolean(isAdmin && reservationAuditTarget)} onClose={() => setReservationAuditTarget(null)} labelledBy="reservation-audit-title" panelClassName="max-w-2xl" busy={isReservationAuditLoading} testId="reservation-audit-modal">
        {reservationAuditTarget && <section className="flex min-h-0 flex-1 flex-col">
            <header className="flex items-start justify-between gap-4 border-b border-[#0F2A43]/10 bg-[#FBFAF6] px-5 py-4 sm:px-6"><div><p className="text-[10px] font-bold uppercase tracking-[0.18em] text-[#80632F]">{localize("Chỉ quản lý", "Managers only")}</p><h2 id="reservation-audit-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Lịch sử hoạt động", "Activity history")} · {reservationAuditTarget.reservationCode}</h2><p className="mt-1 text-sm text-[#66727C]">{localize("Chỉ hiển thị các hành động liên quan đến reservation này.", "Only actions related to this reservation are shown.")}</p></div><button type="button" onClick={() => setReservationAuditTarget(null)} aria-label={localize("Đóng", "Close")} className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full border text-lg text-[#66727C] hover:bg-white">×</button></header>
            <div className="lux-scrollbar min-h-0 flex-1 overflow-y-auto p-5 sm:p-6">{reservationAuditError && <p role="alert" className="rounded-lg bg-rose-50 p-3 text-sm font-semibold text-rose-700">{reservationAuditError}</p>}
            <div className="mb-3 flex flex-wrap gap-2 empty:hidden">
              {completedRefundActions(reservationAuditTarget).map(action => (
                <button key={action.id} type="button" title={action.title} onClick={action.onClick} className="min-h-10 min-w-0 max-w-full rounded-lg border border-[#B8944F]/60 px-3 text-xs font-bold text-[#0F2A43] [overflow-wrap:anywhere] hover:bg-[#F1F0EA]">
                  {action.label}
                </button>
              ))}
            </div>
            <SavedRefundAccounts key={reservationAuditTarget.id} bookingId={reservationAuditTarget.id}/>
            {isReservationAuditLoading ? <div className="space-y-3">{[1, 2, 3].map((item) => <div key={item} className="h-16 animate-pulse rounded-lg bg-[#F1F0EA]" />)}</div> : <ol className="space-y-3">
            {reservationAuditLogs.map((log) => <li key={log.id} className={`rounded-xl border p-4 ${log.riskLevel === "HIGH" || log.riskLevel === "CRITICAL" ? "border-orange-300 bg-orange-50" : "border-[#0F2A43]/10 bg-white"}`}><div className="flex flex-wrap items-start justify-between gap-2"><div><p className="font-bold text-[#0F2A43]">{log.targetType === "BOOKING_EMAIL" || (log.action === "CANCEL" && log.details?.startsWith("Đã xếp hàng email "))
                ? localize("Thông báo qua email", "Email notification")
                : ACTION_LABELS[log.action] || log.action}</p><p className="mt-1 text-xs font-semibold text-[#80632F]">{log.actorName || localize("Hệ thống", "System")} · {log.actorRole}</p></div><time className="font-mono text-[11px] text-[#66727C]">{formatDate(log.occurredAtUtc)}</time></div>
            {log.details && <p className="mt-2 text-sm leading-5 text-[#66727C]">{log.details}</p>}
              {log.targetType === "REFUND_RECIPIENT" && <>
                <RecipientVersionEye bookingId={reservationAuditTarget.id} value={log.oldValue} label={localize("Trước khi đổi", "Previous account")}/>
                <RecipientVersionEye bookingId={reservationAuditTarget.id} value={log.newValue} label={log.oldValue?.recipientId ? localize("Sau khi đổi", "New account") : localize("Tài khoản đã lưu", "Saved account")}/>
              </>}
            {log.targetType && <p className="mt-2 font-mono text-[10px] font-semibold text-[#80632F]">{log.targetType} #{log.targetId || "—"}</p>}
            {log.detail && Object.keys(log.detail).length > 0 && <dl className="mt-3 grid gap-2 rounded-lg bg-[#F1F0EA] p-3 sm:grid-cols-2">
              {Object.entries(log.detail).map(([key, value]) => {
                const label = REFUND_AUDIT_LABELS[key];
                return <div key={key}><dt className="text-[10px] font-bold text-[#66727C]">{label ? localize(...label) : key}</dt>
                  <dd className="mt-0.5 break-words text-xs font-semibold text-[#0F2A43]">{label && key.endsWith("At") && typeof value === "string" ? formatDate(value) : formatAuditValue(value)}</dd></div>;
              })}</dl>}
            {log.targetType === "PAYMENT_REFUND" && <div className="mt-2 flex flex-wrap gap-4">
              <AuditReceiptLink value={log.oldValue} label={localize("Xem biên lai cũ", "View previous receipt")} />
              <AuditReceiptLink value={log.newValue} label={log.detail?.changeReason ? localize("Xem biên lai mới", "View new receipt") : localize("Xem biên lai khi xác nhận", "View receipt at confirmation")} />
            </div>}
          </li>)}</ol>}{!isReservationAuditLoading && !reservationAuditError && reservationAuditLogs.length === 0 && <p className="py-10 text-center text-sm text-[#66727C]">{localize("Chưa có hoạt động được ghi nhận.", "No recorded activity yet.")}</p>}</div></section>}
      </ViewportModal>

      <ViewportModal
        open={Boolean(sePayActionTarget)}
        onClose={closeSePayAction}
        labelledBy="sepay-action-title"
        describedBy="sepay-action-description"
        busy={isActionLoading}
        panelClassName="max-w-lg"
        testId="sepay-action-modal"
      >
        {sePayActionTarget && (
          <form onSubmit={submitSePayAction} className="flex min-h-0 flex-1 flex-col" noValidate>
            <header className="border-b border-[#0F2A43]/10 bg-[#FBFAF6] px-5 py-4 sm:px-6">
              <p className="text-xs font-bold uppercase tracking-[0.16em] text-[#80632F]">{localize("Đối soát SePay", "SePay review")}</p>
              <h2 id="sepay-action-title" className="mt-1 text-xl font-bold text-[#0F2A43]">
                {sePayActionTarget.kind === "MATCH" ? localize("Ghép với giao dịch thanh toán", "Match payment") : sePayActionTarget.kind === "RECOVER" ? localize("Khôi phục giao dịch có kiểm soát", "Controlled payment recovery") : sePayActionTarget.kind === "REFUND" ? localize("Tạo nghĩa vụ hoàn tiền", "Create refund obligation") : localize("Bỏ qua giao dịch", "Ignore transaction")}
              </h2>
              <p id="sepay-action-description" className="mt-1 break-all font-mono text-xs text-[#66727C]">{sePayActionTarget.event.providerReference || sePayActionTarget.event.providerEventId} · {sePayActionTarget.event.eventId} · {sePayActionTarget.event.amount == null ? "—" : formatVND(sePayActionTarget.event.amount)}</p>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 space-y-4 overflow-y-auto px-5 py-5 sm:px-6">
              {sePayActionTarget.kind === "MATCH" ? (
                <>
                  <MatchLookup key={sePayActionTarget.event.eventId} value={sePayActionForm.paymentTransactionId}
                    disabled={isActionLoading || reviewBlocked} onChange={paymentTransactionId => {
                      setSePayActionForm(current => ({ ...current, paymentTransactionId }));
                      setSePayActionError("");
                    }} />
                  {!sePayActionTarget.event.providerOccurredAtUtc && (
                    <DateTimeField tone="operations" label={localize("Thời điểm ngân hàng *", "Bank occurrence time *")} value={sePayActionForm.providerOccurredAtUtc} max={formatDateTimeLocal(new Date())} onValueChange={(value) => { setSePayActionForm((current) => ({ ...current, providerOccurredAtUtc: value })); setSePayActionError(""); }} />
                  )}
                  <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Ghi chú đối soát", "Reconciliation note")}
                    <textarea rows={2} maxLength={500} value={sePayActionForm.note} onChange={(event) => setSePayActionForm((current) => ({ ...current, note: event.target.value }))} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 px-3 py-2 text-sm outline-none focus:border-[#B8944F]" />
                  </label>
                </>
              ) : sePayActionTarget.kind === "RECOVER" ? (
                <>
                  <div className="rounded-xl border border-rose-200 bg-rose-50 p-4 text-xs leading-5 text-rose-950">{localize("Chỉ quản lý. Số tiền, thời điểm và mã lấy từ sự kiện SePay gốc. Không thể sửa ở đây.", "Managers only. The system uses the amount, provider time and transaction identifiers from the stored SePay event; this form cannot edit those financial facts.")}</div>
                  <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Giao dịch có thể khôi phục", "Recoverable payment")} *
                    <select data-modal-autofocus value={sePayActionForm.paymentTransactionId} onChange={(event) => { setSePayActionForm((current) => ({ ...current, paymentTransactionId: event.target.value })); setSePayActionError(""); }} disabled={isRecoveryCandidatesLoading} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm outline-none focus:border-[#B8944F] disabled:opacity-60">
                      <option value="">{isRecoveryCandidatesLoading ? localize("Đang tải...", "Loading...") : localize("Chọn theo mã đơn và giao dịch", "Choose by reservation and transaction")}</option>
                      {sePayRecoveryCandidates.map((candidate) => <option key={candidate.transactionId} value={candidate.transactionId}>{candidate.reservationCode} · {candidate.transactionReference} · {candidate.status} · {formatVND(candidate.amount)}</option>)}
                    </select>
                  </label>
                  {!isRecoveryCandidatesLoading && sePayRecoveryCandidates.length === 0 && <p className="rounded-lg bg-[#F1F0EA] p-3 text-xs font-semibold text-[#66727C]">{localize("Không có giao dịch chờ, đã hủy hoặc thất bại phù hợp. Không thể khôi phục giao dịch đã thành công.", "No eligible PENDING/CANCELLED/FAILED payment exists. Recovery cannot target a SUCCESS payment.")}</p>}
                  <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Nhóm lý do", "Reason code")} *<select value={sePayActionForm.reasonCode} onChange={(event) => setSePayActionForm((current) => ({ ...current, reasonCode: event.target.value }))} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm"><option value="PROVIDER_EVENT_RECOVERY">Event SePay có thật nhưng tự động match thất bại</option><option value="LEGACY_PAYMENT_REFERENCE_MISMATCH">Sai lệch mã giao dịch cũ</option><option value="RECONCILIATION_AFTER_DOWNTIME">Đối soát sau downtime</option></select></label>
                  <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Kết quả kiểm tra", "Investigation note")} *<textarea rows={3} maxLength={500} value={sePayActionForm.note} onChange={(event) => { setSePayActionForm((current) => ({ ...current, note: event.target.value })); setSePayActionError(""); }} placeholder={localize("Nêu sự kiện và giao dịch đã đối chiếu", "Describe the event/payment verification")} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 px-3 py-2 text-sm" /></label>
                  <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Tham chiếu minh chứng", "Evidence reference")} <span className="font-normal text-[#66727C]">({localize("không bắt buộc", "optional")})</span><input maxLength={255} value={sePayActionForm.evidenceReference} onChange={(event) => setSePayActionForm((current) => ({ ...current, evidenceReference: event.target.value }))} placeholder={localize("Ví dụ: ticket đối soát nội bộ", "Example: internal reconciliation ticket")} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 px-3 text-sm" /></label>
                </>
              ) : (
                <>
                  {sePayActionTarget.kind === "REFUND" && <RefundChannelSelector value={sePayActionForm.refundChannel} onChange={(value) => setSePayActionForm((current) => ({ ...current, refundChannel: value }))} localize={localize} />}
                  <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Lý do", "Reason")} *
                    <textarea data-modal-autofocus rows={3} maxLength={500} value={sePayActionForm.reason} onChange={(event) => { setSePayActionForm((current) => ({ ...current, reason: event.target.value })); setSePayActionError(""); }} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 px-3 py-2 text-sm outline-none focus:border-[#B8944F]" />
                  </label>
                </>
              )}
              {sePayActionError && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm font-medium text-rose-700">{sePayActionError}</p>}
            </div>
            <footer className="flex flex-col-reverse gap-2 border-t border-[#0F2A43]/10 bg-white px-5 py-4 sm:flex-row sm:justify-end sm:px-6">
              <button type="button" disabled={isActionLoading} onClick={closeSePayAction} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] disabled:opacity-50">{localize("Đóng", "Close")}</button>
              <button type="submit" disabled={isActionLoading || reviewBlocked || isRecoveryCandidatesLoading || (sePayActionTarget.kind === "MATCH" && !sePayActionForm.paymentTransactionId)} className="min-h-11 rounded-lg bg-[#0F2A43] px-5 text-sm font-bold text-white disabled:opacity-50">{isActionLoading ? localize("Đang xử lý...", "Processing...") : localize("Xác nhận", "Confirm")}</button>
            </footer>
          </form>
        )}
      </ViewportModal>

      <ViewportModal
        open={Boolean(confirmAction)}
        onBackdropClose={confirmAction?.kind==="CASH_REFUND" ? ()=>{
          if (performance.now() >= cashPointerGuard.current) setConfirmAction(null);
        } : undefined}
        onClose={() => setConfirmAction(null)}
        labelledBy="dashboard-confirm-title"
        describedBy="dashboard-confirm-description"
        busy={isActionLoading}
        panelClassName="max-w-md overflow-y-auto!"
        testId="dashboard-confirm-modal"
      >
        {confirmAction && (() => {
          const reservation = "reservation" in confirmAction ? confirmAction.reservation : null;
          if (confirmAction.kind === "CASH_REFUND") {
            if (!operatorScope) return <p role="alert">{localize("Cần đăng nhập lại.","Please sign in again.")}</p>;
            const refund = confirmAction.refund;
            return <CashHandover key={operatorScope+refund.refundId} initial={refund} admin={isAdmin}
              pointerGuard={cashPointerGuard}
              operator={operatorScope} cancelFlow={!!confirmAction.preview} dismiss={()=>setConfirmAction(null)}
              update={async (done,withdrawn)=>{
                await Promise.all([loadPendingRefunds(), loadReservations()]);
                if (done) {
                  showToast(withdrawn ? localize("Đã rút phiếu chưa chi. Kiểm tra lại số tiền.","Outdated unpaid proposal withdrawn. Review the amount.")
                    : localize("Đã xác nhận hoàn tiền mặt tại quầy","Cash refund recorded"),"success");
                  if (selectedReservation && finalPayment && selectedReservation.id === refund.bookingId)
                    await openFinalPayment(selectedReservation,false,true);
                }
              }}/>;
          }
          const copy = confirmAction.kind === "CONFIRM_RESERVATION"
            ? { eyebrow: localize("Xác nhận vận hành", "Operations confirmation"), title: localize("Xác nhận đơn đặt phòng?", "Confirm reservation?"), description: localize(`Đơn ${reservation?.reservationCode} sẽ chuyển sang trạng thái đã xác nhận.`, `Reservation ${reservation?.reservationCode} will become confirmed.`), action: localize("Xác nhận đơn", "Confirm reservation"), tone: "bg-emerald-700 hover:bg-emerald-800" }
            : confirmAction.kind === "NO_SHOW"
              ? { eyebrow: localize("Không đến", "No-show"), title: localize("Đánh dấu khách không đến?", "Mark guest as no-show?"), description: localize(`Đơn ${reservation?.reservationCode} sẽ được xử lý theo chính sách no-show và không thể check-in.`, `Reservation ${reservation?.reservationCode} will follow the no-show policy and cannot be checked in.`), action: localize("Xác nhận không đến", "Confirm no-show"), tone: "bg-orange-700 hover:bg-orange-800" }

                : confirmAction.decision === "reject"
                  ? { eyebrow: localize("Yêu cầu hủy", "Cancellation request"), title: localize("Từ chối yêu cầu hủy?", "Reject cancellation request?"), description: localize(`Đơn ${reservation?.reservationCode} sẽ giữ nguyên và quyết định được lưu audit.`, `Reservation ${reservation?.reservationCode} remains active and the decision is audited.`), action: localize("Từ chối hủy", "Reject cancellation"), tone: "bg-[#0F2A43] hover:bg-[#091E30]" }
                  : { eyebrow: localize("Yêu cầu hủy", "Cancellation request"), title: localize("Hủy không hoàn tiền?", "Cancel without refund?"), description: localize(`Đơn ${reservation?.reservationCode} sẽ bị hủy và số tiền đã trả được ghi nhận theo chính sách không hoàn.`, `Reservation ${reservation?.reservationCode} will be cancelled without creating a refund.`), action: localize("Hủy không hoàn", "Cancel without refund"), tone: "bg-rose-700 hover:bg-rose-800" };
          return (
            <>
              <header className="border-b border-[#0F2A43]/10 bg-[#FBFAF6] px-5 py-4 sm:px-6"><p className="text-xs font-bold uppercase tracking-[0.16em] text-[#80632F]">{copy.eyebrow}</p><h2 id="dashboard-confirm-title" tabIndex={-1} data-modal-autofocus className="mt-1 text-xl font-bold text-[#0F2A43]">{copy.title}</h2></header>
              <div className="space-y-3 px-5 py-5 sm:px-6">

                <p id="dashboard-confirm-description" className="text-sm leading-6 text-[#66727C]">{copy.description}</p>

              </div>
              <footer className="flex flex-col-reverse gap-2 border-t border-[#0F2A43]/10 px-5 py-4 sm:flex-row sm:justify-end sm:px-6"><button type="button" disabled={isActionLoading} onClick={() => setConfirmAction(null)} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] disabled:opacity-50">{localize("Quay lại", "Go back")}</button><button type="button" disabled={isActionLoading} onClick={() => void executeConfirmAction()} className={`min-h-11 rounded-lg px-5 text-sm font-bold text-white disabled:opacity-50 ${copy.tone}`}>{isActionLoading ? localize("Đang xử lý...", "Processing...") : copy.action}</button></footer>
            </>
          );
        })()}
      </ViewportModal>

      <ViewportModal
        open={isWalkInOpen}
        onClose={() => { setIsWalkInOpen(false); setWalkInErrors({}); }}
        labelledBy="walk-in-modal-title"
        busy={isActionLoading}
        panelClassName="max-w-6xl"
        testId="walk-in-modal"
      >
          <form noValidate onSubmit={handleCreateWalkIn} className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden">
            <header className="bg-[#0F2A43] px-5 py-4 text-center text-white sm:px-6">
              <h2 id="walk-in-modal-title" className="font-serif text-2xl font-bold tracking-tight">{localize("Đặt phòng & nhận phòng khách vãng lai", "Walk-in reservation & check-in")}</h2>
              <p className="mt-1 text-[10px] font-bold uppercase tracking-[0.08em] text-[#F6C96B]">{localize("Hệ thống dùng thời gian hiện tại khi nhận và trả phòng", "The system uses the current time for check-in and check-out")}</p>
            </header>

            {walkInErrorMessages.length > 0 && (
              <div role="alert" aria-live="assertive" className="mx-5 mt-4 rounded-xl border border-rose-200 bg-rose-50 px-4 py-3 text-sm text-rose-800 sm:mx-6">
                <p className="font-bold">{localize("Vui lòng sửa thông tin chưa hợp lệ", "Fix the invalid fields")}</p>
                <ul className="mt-1 list-disc space-y-0.5 pl-5 text-xs">
                  {walkInErrorMessages.slice(0, 6).map((message) => <li key={message}>{message}</li>)}
                </ul>
              </div>
            )}

            <div className="grid min-h-0 min-w-0 flex-1 overflow-x-hidden overflow-y-auto lg:grid-cols-[minmax(0,0.9fr)_minmax(0,1.1fr)] lg:overflow-y-hidden">
              <div className="lux-scrollbar min-w-0 space-y-5 overflow-x-hidden border-b border-[#D8DDE1] px-5 py-5 lg:overflow-y-auto lg:border-b-0 lg:border-r sm:px-6">
              <fieldset className="space-y-3">
                <legend className="w-full border-b border-[#0F2A43]/55 pb-2 text-[11px] font-bold uppercase tracking-wider text-[#66727C]">{localize("Thông tin khách đại diện", "Primary guest information")}</legend>
                <label className="grid min-w-0 gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C]">
                  Họ tên khách hàng *
                  <input id="walk-in-customerName" required minLength={2} maxLength={100} autoComplete="name" value={walkInForm.customerName} onChange={(e) => { setWalkInForm({ ...walkInForm, customerName: e.target.value.slice(0, 100) }); clearWalkInError("customerName"); }} placeholder="Nguyễn Văn A" aria-invalid={Boolean(walkInErrors.customerName)} className={`min-w-0 rounded-xl border px-3.5 py-2.5 text-sm font-medium normal-case outline-none transition focus:ring-2 ${walkInErrors.customerName ? "border-rose-500 bg-rose-50 focus:ring-rose-200" : "border-[#D8DDE1] focus:border-[#0F2A43] focus:ring-[#0F2A43]/10"}`} />
                  {walkInErrors.customerName && <span className="text-xs font-semibold normal-case tracking-normal text-rose-700">{walkInErrors.customerName}</span>}
                </label>
                <div className="grid min-w-0 gap-3 sm:grid-cols-2">
                  <label className="grid min-w-0 gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C]">Loại giấy tờ *
                    <select value={walkInForm.customerIdCardType} onChange={(e) => setWalkInForm({ ...walkInForm, customerIdCardType: e.target.value as CheckInGuestDraft["idCardType"] })} className="rounded-xl border border-[#D8DDE1] px-3.5 py-2.5 text-sm font-medium normal-case outline-none focus:border-[#0F2A43]">
                      <option value="CCCD">CCCD</option><option value="CMND">CMND</option><option value="PASSPORT">Hộ chiếu</option>
                    </select>
                  </label>
                  <label className="grid min-w-0 gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C]">Số giấy tờ *
                    <input id="walk-in-customerIdCard" required minLength={4} maxLength={50} value={walkInForm.customerIdCard} onChange={(e) => { setWalkInForm({ ...walkInForm, customerIdCard: e.target.value.slice(0, 50) }); clearWalkInError("customerIdCard"); }} placeholder="Nhập số giấy tờ" aria-invalid={Boolean(walkInErrors.customerIdCard)} className={`min-w-0 rounded-xl border px-3.5 py-2.5 text-sm font-medium normal-case outline-none ${walkInErrors.customerIdCard ? "border-rose-500 bg-rose-50" : "border-[#D8DDE1] focus:border-[#0F2A43]"}`} />
                    {walkInErrors.customerIdCard && <span className="text-xs font-semibold normal-case tracking-normal text-rose-700">{walkInErrors.customerIdCard}</span>}
                  </label>
                  <label className="grid min-w-0 gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C] sm:col-span-2">Số điện thoại *
                    <input id="walk-in-customerPhone" required type="tel" inputMode="tel" maxLength={24} autoComplete="tel" value={walkInForm.customerPhone} onChange={(e) => { setWalkInForm({ ...walkInForm, customerPhone: e.target.value.slice(0, 24) }); clearWalkInError("customerPhone"); }} placeholder="0900000000" aria-invalid={Boolean(walkInErrors.customerPhone)} className={`min-w-0 rounded-xl border px-3.5 py-2.5 text-sm font-medium normal-case outline-none ${walkInErrors.customerPhone ? "border-rose-500 bg-rose-50" : "border-[#D8DDE1] focus:border-[#0F2A43]"}`} />
                    {walkInErrors.customerPhone && <span className="text-xs font-semibold normal-case tracking-normal text-rose-700">{walkInErrors.customerPhone}</span>}
                  </label>
                </div>
                <label className="grid min-w-0 gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C]">
                  Email
                  <input id="walk-in-customerEmail" type="email" maxLength={254} autoComplete="email" value={walkInForm.customerEmail} onChange={(e) => { setWalkInForm({ ...walkInForm, customerEmail: e.target.value.slice(0, 254) }); clearWalkInError("customerEmail"); }} placeholder="khach@example.com" aria-invalid={Boolean(walkInErrors.customerEmail)} className={`min-w-0 rounded-xl border px-3.5 py-2.5 text-sm font-medium normal-case outline-none transition focus:ring-2 ${walkInErrors.customerEmail ? "border-rose-500 bg-rose-50 focus:ring-rose-200" : "border-[#D8DDE1] focus:border-[#0F2A43] focus:ring-[#0F2A43]/10"}`} />
                  {walkInErrors.customerEmail && <span className="text-xs font-semibold normal-case tracking-normal text-rose-700">{walkInErrors.customerEmail}</span>}
                </label>
              </fieldset>

              <fieldset className="space-y-3">
                <legend className="w-full border-b border-[#0F2A43]/55 pb-2 text-[11px] font-bold uppercase tracking-wider text-[#66727C]">Thông tin lưu trú</legend>
                <div className="grid min-w-0 gap-3 sm:grid-cols-2">
                  <label className="grid gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C]">Số khách *
                    <input id="walk-in-guestCount" type="number" min="1" step="1" value={walkInForm.guestCount} onChange={(e) => { setWalkInForm({ ...walkInForm, guestCount: e.target.value }); clearWalkInError("guestCount"); }} aria-invalid={Boolean(walkInErrors.guestCount)} className={`min-w-0 rounded-xl border px-3.5 py-2.5 text-sm font-medium normal-case outline-none ${walkInErrors.guestCount ? "border-rose-500 bg-rose-50" : "border-[#D8DDE1] focus:border-[#0F2A43]"}`} />
                    {walkInErrors.guestCount && <span className="text-xs font-semibold normal-case tracking-normal text-rose-700">{walkInErrors.guestCount}</span>}
                  </label>
                  <div className="grid gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C]">Nguồn đơn
                    <div className="rounded-xl border border-[#D8DDE1] bg-[#FBFAF6] px-3.5 py-2.5 text-center text-sm font-bold normal-case text-[#B0003A]">Walk-in</div>
                  </div>
                  <div className="grid gap-1.5 text-[10px] font-bold uppercase tracking-wider text-[#66727C] sm:col-span-2">Thời gian hiện tại
                    <div className="rounded-xl border border-[#D8DDE1] bg-[#FBFAF6] px-3.5 py-2.5 text-sm font-semibold normal-case tabular-nums text-[#0F2A43]">{walkInNow.toLocaleString("vi-VN")}</div>
                  </div>
                  <div id="walk-in-checkOut" tabIndex={-1} className="min-w-0 sm:col-span-2">
                    <DateTimeField
                      tone="operations"
                      label={localize("Giờ dự kiến trả phòng *", "Expected check-out time *")}
                      value={walkInForm.checkOut}
                      min={formatDateTimeLocal(walkInNow)}
                      onValueChange={(value) => { setWalkInForm({ ...walkInForm, checkOut: value }); clearWalkInError("checkOut"); }}
                    />
                    {walkInErrors.checkOut && <p className="mt-1.5 text-xs font-semibold normal-case text-rose-700">{walkInErrors.checkOut}</p>}
                  </div>
                </div>
              </fieldset>

              </div>
              <div className="lux-scrollbar min-w-0 overflow-x-hidden px-5 py-5 lg:overflow-y-auto sm:px-6">

              <fieldset className="space-y-3">
                <legend className="w-full border-b border-[#0F2A43]/55 pb-2 text-[11px] font-bold uppercase tracking-wider text-[#66727C]">Thanh toán khi tạo walk-in</legend>
                <div className="grid gap-2 sm:grid-cols-3">
                  {([
                    ["NONE", "Chưa thu tiền", "Có thể thanh toán khi trả phòng"],
                    ["CASH", "Tiền mặt", "Ghi nhận thanh toán tại quầy"],
                    ["SEPAY", "SePay VietQR", "Quét QR và chờ ngân hàng xác nhận"],
                  ] as const).map(([value, title, description]) => (
                    <label key={value} className={`cursor-pointer rounded-xl border p-3 transition ${walkInPaymentMethod === value ? "border-[#0F2A43] bg-[#E5E9ED]" : "border-[#D8DDE1] hover:border-[#66727C]"}`}>
                      <input type="radio" name="walkInPayment" value={value} checked={walkInPaymentMethod === value} onChange={() => {setWalkInPaymentMethod(value); setWalkInPayer(null); setVisitorPayer("");}} className="mr-2 accent-[#0F2A43]" />
                      <span className="text-sm font-bold text-[#0F2A43]">{title}</span>
                      <span className="mt-1 block pl-5 text-[10px] font-medium text-[#66727C]">{description}</span>
                    </label>
                  ))}
                </div>
                {walkInPaymentMethod === "CASH" && <div className="grid gap-2 text-sm">
                  <label>{localize("Người nộp tiền mặt cho toàn đơn", "Cash payer for the booking")}
                    <select className="mt-1 min-h-11 w-full min-w-0 rounded-lg border px-3" required
                      value={walkInPayer === "visitor" ? "visitor" : payerChoice ? String(payerChoices.indexOf(payerChoice)) : ""}
                      onChange={e => {const value = e.target.value;
                        setWalkInPayer(value === "visitor" ? "visitor" : value ? payerChoices[Number(value)].guest : null);
                        setVisitorPayer("");
                      }}>
                      <option value="">{localize("Chọn người thực nộp", "Select payer")}</option>
                      {payerChoices.map((item,i) => <option key={i} value={i}>{item.label}</option>)}
                      <option value="visitor">{localize("Người khác", "Someone else")}</option>
                    </select>
                  </label>
                  {walkInPayer === "visitor" && <label>{localize("Họ tên người nộp", "Payer name")}
                    <input required minLength={2} maxLength={100} value={visitorPayer} onChange={e => setVisitorPayer(e.target.value)}
                      className="mt-1 min-h-11 w-full rounded-lg border px-3" />
                  </label>}
                </div>}
              </fieldset>

              {selectedWalkInRoomTypes.length > 0 && <fieldset className="space-y-3 rounded-xl border border-orange-200 bg-orange-50/60 p-4">
                <legend className="px-2 text-[11px] font-bold uppercase tracking-wider text-orange-800">{localize("Ngoại lệ giá walk-in", "Walk-in price exception")}</legend>
                <p className="text-xs leading-5 text-orange-900">{localize("Giữ tắt để dùng giá hệ thống. Chỉ bật khi có phê duyệt nghiệp vụ; giá nhập là tổng giá lưu trú cho một phòng và bắt buộc ghi lý do.", "Leave off to use system pricing. Enable only for an approved exception; enter the total stay price per room and document the reason.")}</p>
                <div className="space-y-3">{selectedWalkInRoomTypes.map((roomType) => {
                  const draft = walkInPriceOverrides[roomType.roomTypeId] || { enabled: false, amount: "", reasonCode: "APPROVED_WALK_IN_RATE", note: "" };
                  const updateDraft = (value: Partial<WalkInPriceOverrideDraft>) => setWalkInPriceOverrides((current) => ({ ...current, [roomType.roomTypeId]: { ...draft, ...value } }));
                  return <div key={roomType.roomTypeId} className="rounded-lg border border-orange-200 bg-white p-3">
                    <div className="flex flex-wrap items-center justify-between gap-3"><div><p className="text-sm font-bold text-[#0F2A43]">{localize(roomType.name, roomType.nameEn)} × {roomType.quantity}</p><p className="text-[11px] text-[#66727C]">{localize("Giá hệ thống được tính và khóa theo thời lượng khi tạo đơn", "The system rate is calculated and locked from the stay duration")}</p></div><label className="flex cursor-pointer items-center gap-2 text-xs font-bold text-orange-800"><input type="checkbox" checked={draft.enabled} onChange={(event) => updateDraft({ enabled: event.target.checked })} className="h-4 w-4 accent-orange-700" />{localize("Nhập giá khác", "Override")}</label></div>
                    {draft.enabled && <div className="mt-3 grid gap-3 sm:grid-cols-2"><label className="grid gap-1 text-[10px] font-bold uppercase text-[#66727C]">{localize("Giá lưu trú / phòng (VND)", "Stay price / room (VND)")} *<input inputMode="numeric" value={draft.amount} onChange={(event) => updateDraft({ amount: event.target.value.replace(/[^0-9]/g, "") })} className="min-h-10 rounded-lg border px-3 text-right text-sm font-bold normal-case" /></label><label className="grid gap-1 text-[10px] font-bold uppercase text-[#66727C]">{localize("Loại phê duyệt", "Approval type")} *<select value={draft.reasonCode} onChange={(event) => updateDraft({ reasonCode: event.target.value })} className="min-h-10 rounded-lg border bg-white px-3 text-sm normal-case"><option value="APPROVED_WALK_IN_RATE">{localize("Giá walk-in đã duyệt", "Approved walk-in rate")}</option><option value="SERVICE_RECOVERY">{localize("Bù trải nghiệm dịch vụ", "Service recovery")}</option><option value="CONTRACTED_RATE">{localize("Giá hợp đồng", "Contracted rate")}</option></select></label><label className="grid gap-1 text-[10px] font-bold uppercase text-[#66727C] sm:col-span-2">{localize("Căn cứ / người phê duyệt", "Basis / approver")} *<textarea rows={2} maxLength={500} value={draft.note} onChange={(event) => updateDraft({ note: event.target.value })} className="resize-none rounded-lg border px-3 py-2 text-sm normal-case" /></label></div>}
                  </div>;
                })}</div>
              </fieldset>}

              <fieldset className="space-y-3 rounded-xl border border-[#B8944F]/35 bg-[#FBFAF6] p-4">
                <legend className="px-2 text-[11px] font-bold uppercase tracking-wider text-[#80632F]">
                  {localize("Dịch vụ thêm khi tạo walk-in", "Add-on services for this walk-in")}
                </legend>
                <p className="text-xs leading-5 text-[#66727C]">
                  {localize(
                    "Dịch vụ được cộng vào tổng đơn trước khi ghi nhận tiền mặt, tạo QR hoặc để lại công nợ.",
                    "Services are added before cash collection, QR creation, or leaving the balance unpaid.",
                  )}
                </p>
                {walkInAddOnError && (
                  <p role="status" className="rounded-lg border border-amber-200 bg-amber-50 p-3 text-xs font-semibold text-amber-900">
                    {walkInAddOnError}
                  </p>
                )}
                <BookingAddOnSelector
                  services={walkInAddOnCatalog}
                  selections={walkInAddOnSelections}
                  guestCount={walkInGuestCount}
                  nights={walkInServiceNights}
                  loading={isWalkInAddOnLoading}
                  disabled={isActionLoading}
                  onChange={setWalkInAddOnSelections}
                />
              </fieldset>

              <fieldset className="space-y-3">
                <legend id="walk-in-rooms" tabIndex={-1} className="w-full border-b border-[#0F2A43]/55 pb-2 text-[11px] font-bold uppercase tracking-wider text-[#66727C]">Chọn phòng trống sạch *</legend>
                {walkInErrors.rooms && <p className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-xs font-semibold text-rose-700">{walkInErrors.rooms}</p>}
                {walkInRooms.length === 0 ? <p className="rounded-xl bg-[#FBFAF6] p-4 text-center text-sm font-medium text-[#66727C]">Không có phòng trống sạch phù hợp.</p> : (
                  <div className="grid gap-2 md:grid-cols-2">
                    {walkInRooms.map((room) => {
                      const selected = selectedWalkInRoomIds.includes(room.id);
                      return <label key={room.id} className={`flex cursor-pointer items-center gap-3 rounded-xl border px-3 py-2.5 transition ${selected ? "border-[#0F2A43] bg-[#E5E9ED]" : "border-[#D8DDE1] bg-white hover:border-[#66727C]"}`}>
                        <input type="checkbox" checked={selected} onChange={() => toggleWalkInRoom(room.id)} className="h-4 w-4 accent-[#0F2A43]" />
                        <span><span className="block text-sm font-bold text-[#0F2A43]">{localize("Phòng", "Room")} #{room.roomName}</span><span className="block text-[10px] font-medium text-[#66727C]">{localize(room.roomTypeName, room.roomTypeNameEn)} · {localize(`Tối đa ${normalizeGuestCapacity(room.maxGuestsPerRoom)} khách`, `Up to ${normalizeGuestCapacity(room.maxGuestsPerRoom)} guests`)}</span></span>
                      </label>;
                    })}
                  </div>
                )}
                {selectedWalkInRoomIds.length > 0 && (
                  <p className={`rounded-lg px-3 py-2 text-xs font-semibold ${walkInEnteredGuestCount <= Number(walkInForm.guestCount || 0) && Number(walkInForm.guestCount || 0) <= selectedWalkInGuestCapacity ? "bg-emerald-50 text-emerald-800" : "bg-amber-50 text-amber-900"}`}>
                    {localize(
                      `Đã nhập ${walkInEnteredGuestCount}/${walkInForm.guestCount || 0} khách · Sức chứa các phòng ${selectedWalkInGuestCapacity}`,
                      `${walkInEnteredGuestCount}/${walkInForm.guestCount || 0} guests entered · Room capacity ${selectedWalkInGuestCapacity}`,
                    )}
                  </p>
                )}
                <div className="space-y-3">
                  {walkInRooms.filter((room) => selectedWalkInRoomIds.includes(room.id)).map((room) => (
                    <div key={`guests-${room.id}`} className={`min-w-0 rounded-xl border bg-[#FBFAF6] p-3 ${walkInErrors[`room:${room.id}`] ? "border-rose-300" : "border-[#D8DDE1]"}`}>
                      <div className="mb-3 flex items-center justify-between gap-3"><p className="text-sm font-bold text-[#0F2A43]">Khách phòng #{room.roomName} <span className="text-xs font-semibold text-[#66727C]">({(walkInGuestsByRoom[room.id] || []).length}/{normalizeGuestCapacity(room.maxGuestsPerRoom)})</span></p><button type="button" disabled={(walkInGuestsByRoom[room.id] || []).length >= normalizeGuestCapacity(room.maxGuestsPerRoom) || (Number(walkInForm.guestCount) > 0 && walkInEnteredGuestCount >= Number(walkInForm.guestCount))} onClick={() => addWalkInGuest(room.id)} className="text-xs font-bold text-[#80632F] disabled:cursor-not-allowed disabled:opacity-40">+ Thêm khách</button></div>
                      {walkInErrors[`room:${room.id}`] && <p id={`walk-in-room:${room.id}`} tabIndex={-1} className="mb-2 rounded-lg bg-rose-50 px-3 py-2 text-xs font-semibold text-rose-700">{walkInErrors[`room:${room.id}`]}</p>}
                      <div className="space-y-2">
                        {(walkInGuestsByRoom[room.id] || []).map((guest, guestIndex) => (
                          <div key={guestIndex} className="grid min-w-0 gap-2 rounded-lg border border-[#D8DDE1] bg-white p-2 sm:grid-cols-2">
                            <label className="grid min-w-0 gap-1 text-[10px] font-bold uppercase text-[#66727C] sm:col-span-2">Họ tên *<input id={`walk-in-guest:${room.id}:${guestIndex}:fullName`} value={guest.fullName} onChange={(e) => { updateWalkInGuest(room.id, guestIndex, { fullName: e.target.value.slice(0, 100) }); clearWalkInError(`guest:${room.id}:${guestIndex}:fullName`); }} placeholder="Họ tên khách" aria-invalid={Boolean(walkInErrors[`guest:${room.id}:${guestIndex}:fullName`])} className={`min-w-0 rounded-lg border px-2 py-2 text-xs font-medium normal-case ${walkInErrors[`guest:${room.id}:${guestIndex}:fullName`] ? "border-rose-500 bg-rose-50" : "border-[#D8DDE1]"}`} />{walkInErrors[`guest:${room.id}:${guestIndex}:fullName`] && <span className="font-semibold normal-case text-rose-700">{walkInErrors[`guest:${room.id}:${guestIndex}:fullName`]}</span>}</label>
                            <label className="grid min-w-0 gap-1 text-[10px] font-bold uppercase text-[#66727C]">Điện thoại<input id={`walk-in-guest:${room.id}:${guestIndex}:phone`} type="tel" inputMode="tel" maxLength={24} value={guest.phone} onChange={(e) => { updateWalkInGuest(room.id, guestIndex, { phone: e.target.value }); clearWalkInError(`guest:${room.id}:${guestIndex}:phone`); }} placeholder="0900000000" aria-invalid={Boolean(walkInErrors[`guest:${room.id}:${guestIndex}:phone`])} className={`min-w-0 rounded-lg border px-2 py-2 text-xs font-medium normal-case ${walkInErrors[`guest:${room.id}:${guestIndex}:phone`] ? "border-rose-500 bg-rose-50" : "border-[#D8DDE1]"}`} />{walkInErrors[`guest:${room.id}:${guestIndex}:phone`] && <span className="font-semibold normal-case text-rose-700">{walkInErrors[`guest:${room.id}:${guestIndex}:phone`]}</span>}</label>
                            <label className="grid min-w-0 gap-1 text-[10px] font-bold uppercase text-[#66727C]">Số giấy tờ<input id={`walk-in-guest:${room.id}:${guestIndex}:idCard`} maxLength={50} value={guest.idCardNumber} onChange={(e) => { updateWalkInGuest(room.id, guestIndex, { idCardNumber: e.target.value }); clearWalkInError(`guest:${room.id}:${guestIndex}:idCard`); }} placeholder="CCCD / hộ chiếu" aria-invalid={Boolean(walkInErrors[`guest:${room.id}:${guestIndex}:idCard`])} className={`min-w-0 rounded-lg border px-2 py-2 text-xs font-medium normal-case ${walkInErrors[`guest:${room.id}:${guestIndex}:idCard`] ? "border-rose-500 bg-rose-50" : "border-[#D8DDE1]"}`} />{walkInErrors[`guest:${room.id}:${guestIndex}:idCard`] && <span className="font-semibold normal-case text-rose-700">{walkInErrors[`guest:${room.id}:${guestIndex}:idCard`]}</span>}</label>
                            <div className="flex min-h-11 items-center justify-between gap-2 sm:col-span-2"><label className="cursor-pointer text-[10px] font-bold"><input type="radio" name={`primary-${room.id}`} checked={guest.isPrimary} onChange={() => { setWalkInGuestsByRoom((current) => ({ ...current, [room.id]: current[room.id].map((item, index) => ({ ...item, isPrimary: index === guestIndex })) })); clearWalkInError(`room:${room.id}`); }} className="mr-1" />Đại diện</label>{(walkInGuestsByRoom[room.id] || []).length > 1 && <button type="button" onClick={() => removeWalkInGuest(room.id, guestIndex)} className="text-xs font-bold text-rose-700">Xóa</button>}</div>
                          </div>
                        ))}
                      </div>
                    </div>
                  ))}
                </div>
              </fieldset>
              </div>
            </div>

            <footer className="flex items-center justify-end gap-3 border-t border-[#D8DDE1] bg-[#FBFAF6] px-6 py-4">
              <button type="button" onClick={() => { setIsWalkInOpen(false); setWalkInErrors({}); }} className="rounded-xl border border-[#0F2A43] bg-white px-5 py-2.5 text-xs font-bold uppercase transition hover:bg-[#F1F0EA] active:scale-[0.98]">Hủy</button>
              <button disabled={isActionLoading || selectedWalkInRoomIds.length === 0} className="rounded-xl bg-[#0F2A43] px-5 py-2.5 text-xs font-bold uppercase text-white transition hover:bg-[#091E30] active:scale-[0.98] disabled:cursor-not-allowed disabled:bg-[#9AA4B5]">{isActionLoading ? "Đang xử lý..." : `Hoàn tất check-in (${selectedWalkInRoomIds.length} phòng)`}</button>
            </footer>
          </form>
      </ViewportModal>

      {selectedReservation && checkInDrafts.length > 0 && (
        <ViewportModal open onClose={closeReservationModal} labelledBy="check-in-modal-title" busy={isActionLoading} panelClassName={checkInModalWidth} testId="check-in-modal">
          <section className="lux-scrollbar relative min-h-0 flex-1 overflow-y-auto p-5">
            <button
              type="button"
              onClick={closeReservationModal}
              aria-label={localize("Đóng hộp thoại nhận phòng", "Close check-in modal")}
              className="absolute right-4 top-4 flex h-9 w-9 items-center justify-center rounded-full border border-[#0F2A43]/10 bg-[#F1F0EA] text-sm font-black text-[#66727C] shadow-sm hover:border-[#B8944F] hover:bg-white hover:text-[#0F2A43]"
            >
              x
            </button>
            <div className="mb-5 border-b border-[#0F2A43]/10 pb-5 pr-12">
              <div className="flex flex-wrap items-center gap-3">
                <h2 id="check-in-modal-title" className="font-serif text-2xl font-bold text-[#0F2A43]">{localize("Nhận phòng", "Check in")} {selectedReservation.reservationCode}</h2>
                <span className="rounded-full bg-[#E5E9ED] px-3 py-1 text-xs font-bold text-[#0F2A43]">{localize(`${checkInDrafts.length} phòng`, checkInDrafts.length === 1 ? "1 room" : `${checkInDrafts.length} rooms`)}</span>
                <span className={`rounded-full px-3 py-1 text-xs font-bold ${checkInEnteredGuestCount <= checkInGuestCapacity ? "bg-emerald-50 text-emerald-800" : "bg-rose-50 text-rose-700"}`}>{localize(`${checkInEnteredGuestCount}/${checkInGuestCapacity} khách thực tế`, `${checkInEnteredGuestCount}/${checkInGuestCapacity} actual guests`)}</span>
                <span className="rounded-full bg-[#F3E9D7] px-3 py-1 text-xs font-bold text-[#80632F]">{localize(`Đã khai báo ${selectedReservation.guestCount}`, `Declared ${selectedReservation.guestCount}`)}</span>
              </div>
              <button type="button" disabled={isActionLoading || checkInGuard === "blocked"} onClick={() => void refreshCheckInChoices()} className="mt-2 rounded-lg border border-[#0F2A43]/25 px-3 py-2 text-sm font-bold text-[#0F2A43] disabled:opacity-50">
                {checkInGuard === "ready" ? localize("Tìm phòng trống sạch cùng hạng", "Find clean rooms of the booked type")
                  : localize("Xem thông tin mới", "Check latest details")}
              </button>
              {checkInFeedback && <p role="status" className="mt-2 rounded-lg bg-amber-50 p-2 text-sm font-bold text-amber-950">{checkInFeedback}</p>}
              {checkInEnteredGuestCount > selectedReservation.guestCount && (
                <p className="mt-2 rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-xs font-semibold leading-5 text-amber-900">{localize("Có khách phát sinh so với lúc đặt. Hệ thống sẽ tính lại phụ thu theo đúng hạng phòng đã chọn và đưa khoản chênh lệch vào đối soát trả phòng.", "There are additional guests compared with the booking. The system recalculates the surcharge for the selected room type and includes the difference in checkout reconciliation.")}</p>
              )}
            </div>
            <div className={`grid gap-4 ${checkInGridColumns}`}>
              {checkInDrafts.map((draft) => {
                const roomsForType = availableRooms.filter((room) => room.roomTypeId === draft.roomTypeId
                  && room.status === "AVAILABLE" && room.cleaningStatus === "CLEAN"
                  && !checkInDrafts.some(other => other.key !== draft.key && other.roomId === String(room.id)));
                return (
                  <div key={draft.key} className="rounded-[1.25rem] border border-[#0F2A43]/10 bg-[#F1F0EA] p-4">
                    <div className="mb-3 flex items-center justify-between gap-3"><p className="text-xs font-bold uppercase tracking-wider text-[#80632F]">{localize(draft.roomTypeName, draft.roomTypeNameEn)}</p><span className="text-xs font-semibold text-[#66727C]">{draft.guests.length}/{draft.maxGuestsPerRoom} {localize("khách", "guests")}</span></div>
                    <p className="mb-3 rounded-lg border border-[#B8944F]/20 bg-white/75 px-3 py-2 text-xs leading-5 text-[#5F5547]">{localize(
                      `Giá gồm ${draft.includedGuestsPerRoom} khách/phòng · tối đa ${draft.maxGuestsPerRoom}${draft.extraGuestPricePerCycle > 0 ? ` · phụ thu ${formatVND(draft.extraGuestPricePerCycle)}/khách/chu kỳ` : ""}`,
                      `${draft.includedGuestsPerRoom} guests included per room · maximum ${draft.maxGuestsPerRoom}${draft.extraGuestPricePerCycle > 0 ? ` · ${formatVND(draft.extraGuestPricePerCycle)}/extra guest/cycle` : ""}`,
                    )}</p>
                    <div className="grid gap-3 md:grid-cols-2">
                      <select aria-label={localize("Phòng nhận", "Check-in room")} disabled={isActionLoading || checkInGuard !== "ready"} value={draft.roomId} onChange={(e) => updateDraft(draft.key, { roomId: e.target.value })} className="rounded-xl border border-[#0F2A43]/10 px-3 py-2.5 text-sm outline-none focus:border-[#B8944F] md:col-span-2">
                        <option value="">{roomsForType.length
                          ? localize("Chọn phòng còn trống", "Select available room")
                          : localize("Chưa có căn trống sạch cùng hạng", "No clean room of this type is available yet")}</option>
                        {roomsForType.map((room) => (
                          <option key={room.id} value={room.id}>#{room.roomName} - {{ CLEAN: localize("Sạch", "Clean"), DIRTY: localize("Bẩn", "Dirty"), IN_PROGRESS: localize("Đang dọn", "Cleaning") }[room.cleaningStatus] || room.cleaningStatus}</option>
                        ))}
                      </select>
                      <div className="space-y-2 md:col-span-2">
                        {draft.guests.map((guest, guestIndex) => (
                          <div key={guestIndex} className="grid gap-2 rounded-xl border border-[#0F2A43]/10 bg-white p-3 md:grid-cols-2">
                            <input required minLength={2} maxLength={100} value={guest.fullName} onChange={(e) => updateGuestDraft(draft.key, guestIndex, { fullName: e.target.value.slice(0, 100) })} placeholder={localize("Họ tên khách *", "Guest full name *")} className="rounded-lg border px-3 py-2 text-sm" />
                            <input type="tel" inputMode="tel" maxLength={24} value={guest.phone} onChange={(e) => updateGuestDraft(draft.key, guestIndex, { phone: e.target.value.slice(0, 24) })} placeholder={localize("Số điện thoại", "Phone")} className="rounded-lg border px-3 py-2 text-sm" />
                            <input type="email" maxLength={254} value={guest.email} onChange={(e) => updateGuestDraft(draft.key, guestIndex, { email: e.target.value.slice(0, 254) })} placeholder={localize("Email (không bắt buộc)", "Email (optional)")} className="rounded-lg border px-3 py-2 text-sm" />
                            <input maxLength={50} value={guest.idCardNumber} onChange={(e) => updateGuestDraft(draft.key, guestIndex, { idCardNumber: e.target.value.slice(0, 50) })} placeholder={localize("Số giấy tờ (không bắt buộc)", "ID number (optional)")} className="rounded-lg border px-3 py-2 text-sm" />
                            <label className="text-xs font-bold"><input type="radio" name={`online-primary-${draft.key}`} checked={guest.isPrimary} onChange={() => setCheckInDrafts((current) => current.map((item) => item.key === draft.key ? { ...item, guests: item.guests.map((value, index) => ({ ...value, isPrimary: index === guestIndex })) } : item))} className="mr-2" />{localize("Khách chính", "Primary guest")}</label>
                            {draft.guests.length > 1 && <button type="button" onClick={() => removeGuestDraft(draft.key, guestIndex)} className="justify-self-end text-xs font-bold text-rose-700">{localize("Xóa", "Remove")}</button>}
                          </div>
                        ))}
                        <button type="button" disabled={draft.guests.length >= draft.maxGuestsPerRoom} onClick={() => addGuestDraft(draft.key)} className="text-xs font-bold text-[#80632F] disabled:cursor-not-allowed disabled:opacity-40">+ {localize("Thêm khách vào phòng này", "Add guest to this room")}</button>
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
            <div className="mt-5 flex justify-end">
              <button disabled={isActionLoading || checkInGuard !== "ready" || checkInDrafts.some(draft => !draft.roomId)} onClick={handleSubmitCheckIn} className="rounded-xl bg-[#0F2A43] px-5 py-3 text-xs font-bold uppercase tracking-wider text-white shadow-sm hover:bg-[#091E30] hover:shadow-md active:scale-[0.98] disabled:cursor-not-allowed disabled:opacity-60">
                {localize("Xác nhận nhận phòng", "Submit check-in")}
              </button>
            </div>
          </section>
        </ViewportModal>
      )}

      {deskQr && operatorScope && (
        <DeskPaymentQr key={operatorScope + ":" + deskQr.transactionId} source={deskQr} onExit={leaveDeskQr} />
      )}

      {tender && selectedReservation && finalPayment && !departureTarget && (
        <CheckoutTenderDialog tender={tender} paid={finalPayment.paidAmount}
          due={finalPayment.totalAmount - finalPayment.paidAmount} busy={isActionLoading}
          pending={tender.method === "SEPAY" ? finalPayment.pendingWholeStayAmount : undefined}
          onCancel={() => setTender(null)} onConfirm={confirmTender} />
      )}

      {selectedReservation && finalPayment && !departureTarget && !tender && (
        <ViewportModal open onClose={closeReservationModal} labelledBy="checkout-reconciliation-title" busy={isActionLoading} panelClassName="max-w-3xl" testId="checkout-modal">
          {cashNotice && <p role={cashNotice.success ? "status" : "alert"}
            className={`shrink-0 border-b px-5 py-3 text-sm font-semibold ${cashNotice.success
              ? "border-emerald-200 bg-emerald-50 text-emerald-900" : "border-amber-300 bg-amber-50 text-amber-950"}`}>
            {cashNotice.message}
          </p>}
          <section className="lux-scrollbar relative min-h-0 flex-1 overflow-y-auto">
            <button
              type="button"
              onClick={closeReservationModal}
              aria-label={localize("Đóng hộp thoại đối soát", "Close reconciliation modal")}
              className="absolute right-4 top-4 flex h-9 w-9 items-center justify-center rounded-full border border-[#0F2A43]/10 bg-[#F1F0EA] text-sm font-black text-[#66727C] shadow-sm hover:border-[#B8944F] hover:bg-white hover:text-[#0F2A43]"
            >
              x
            </button>
            <div className="border-b border-[#0F2A43]/10 px-6 py-5 pr-16">
              <p className="text-xs font-bold uppercase tracking-[0.14em] text-[#66727C]">{localize("Đối soát trả phòng", "Checkout reconciliation")}</p>
              <h2 id="checkout-reconciliation-title" className="mt-1 text-2xl font-bold text-[#0F2A43]">{localize("Đơn đặt phòng", "Reservation")} {selectedReservation.reservationCode}</h2>
              <p className="mt-1 text-sm text-[#66727C]">{localize("Kiểm tra tiền phòng, phụ phí và khoản đã thanh toán trước khi trả phòng.", "Review room charges, fees and payments before checkout.")}</p>
            </div>
            {(selectedReservation.roomTypes?.reduce((sum,line)=>sum+line.quantity,0)??0)>1 ?
              <div>
                <div className="flex flex-wrap justify-between gap-1 px-6 pt-3 text-sm font-semibold">
                  <span>{selectedReservation.customerName}</span>
                  <span>{formatDate(selectedReservation.checkIn)} → {formatDate(selectedReservation.checkOut)}</span>
                </div>
                {finalPayment.uncoveredRefundAmount>0 && (
                  <button type="button" className="mx-6 mt-2 min-h-11 rounded-lg border border-amber-700 px-3 text-sm font-bold"
                    disabled={isActionLoading || finalPayment.paymentPending} onClick={handleCheckoutRefund}>
                    {localize("Lập lại khoản hoàn ngoài lệnh", "Reissue unmatched refund")} · {formatVND(finalPayment.uncoveredRefundAmount)}
                  </button>
                )}
                <StayCheckout key={selectedReservation.id} id={selectedReservation.id} start={stayStart}
                  matched={finalPayment.reconciliationStatus==="MATCHED"} busy={isActionLoading}
                  priceDetails={()=>setIsChargeBreakdownOpen(true)} editFee={openCheckoutAdditionalFee}
                  escalate={openCheckoutEscalation}
                  legacy={()=>{setDepartureTarget(selectedReservation);setSelectedReservation(null);setFinalPayment(null);}}
                  refresh={()=>{void loadPendingRefunds();void loadReservations();void openFinalPayment(selectedReservation,false,true);}}
                  completed={()=>{closeReservationModal();void loadReservations();showToast(localize("Đã trả phòng","Checked out"),"success");}}
                  claim={id=>{
                    const refund=pendingRefunds.find(r=>r.refundId===id && r.bookingId===selectedReservation.id);
                    if (id===finalPayment.outdatedCheckoutRefundId) return checkoutReview;
                    return <>{finalPayment.checkoutPayoutNeedsReview && checkoutReview}
                      {refund ? renderRefundItem(refund,false) : null}</>;
                  }}/>
              </div> : <>
            <div className={`mx-6 mt-5 rounded-xl border p-4 ${finalPayment.reconciliationStatus === "MATCHED" ? "border-emerald-200 bg-emerald-50" : "border-amber-300 bg-amber-50"}`}>
              <p className={`text-xs font-black uppercase tracking-wider ${finalPayment.reconciliationStatus === "MATCHED" ? "text-emerald-700" : "text-amber-800"}`}>{finalPayment.reconciliationStatus === "MATCHED" ? localize("Đối soát đã khớp", "Reconciliation matched") : localize("Đối soát chưa khớp", "Reconciliation mismatch")}</p>
              <div className="mt-1 flex flex-wrap gap-x-6 gap-y-1 text-lg font-bold tabular-nums text-[#0F2A43]">
                <p>{finalPayment.refundPending ? localize("Tạm tính sau hoàn", "Projected after refund") : localize("Đã thu", "Collected")}: {formatVND(finalPayment.paidAmount)}</p>
                <p>{finalPayment.refundPending ? localize("Tổng hóa đơn", "Bill total") : localize("Tổng chi phí", "Total charges")}: {formatVND(finalPayment.totalAmount)}</p>
              </div>
              {finalPayment.blockingReasons.length > 0 && <ul className="mt-3 list-disc space-y-1 pl-5 text-xs font-medium text-amber-900">{finalPayment.blockingReasons.map((reason) => <li key={reason}>{checkoutReason(reason, localize)}</li>)}</ul>}
            </div>
            <div className="grid gap-5 p-6 md:grid-cols-[1.15fr_0.85fr]">
              <div className="rounded-xl border border-[#0F2A43]/10 bg-[#F1F0EA] p-5">
                <div className="flex flex-wrap items-center justify-between gap-3">
                  <div>
                    <h3 className="text-sm font-bold text-[#0F2A43]">{localize("Tóm tắt chi phí", "Charge summary")}</h3>
                    <p className="mt-1 text-xs text-[#66727C]">{localize("Mở cách tính để giải thích từng gói giờ, qua đêm hoặc ngày đêm cho khách.", "Open the calculation to explain every hourly, overnight, or daily package.")}</p>
                  </div>
                  <button type="button" onClick={() => setIsChargeBreakdownOpen(true)} className="min-h-10 rounded-lg border border-[#B8944F]/70 bg-white px-3 text-xs font-bold text-[#0F2A43] transition hover:border-[#B8944F] hover:bg-[#F0EADF]">
                    {localize("Xem cách tính", "View calculation")}
                  </button>
                </div>
                <div className="mt-4 space-y-3 text-sm tabular-nums">
                  <div className="flex justify-between gap-4"><span className="text-[#66727C]">{localize("Tiền phòng dự kiến", "Planned room charge")}</span><span className="font-semibold">{formatVND(finalPayment.plannedRoomCharge)}</span></div>
                  {(finalPayment.earlyCheckoutAdjustment || 0) > 0 && <div className="flex justify-between gap-4 text-blue-700"><span>{localize("Giảm do trả phòng sớm", "Early checkout adjustment")}</span><span className="font-semibold">− {formatVND(finalPayment.earlyCheckoutAdjustment)}</span></div>}
                  <div className="flex justify-between gap-4 border-t border-[#0F2A43]/10 pt-3"><span className="font-semibold text-[#0F2A43]">{localize("Tiền phòng thực tế", "Actual room charge")}</span><span className="font-bold text-[#0F2A43]">{formatVND(finalPayment.roomCharge)}</span></div>
                  {finalPayment.pricingVersion === "MOTEL_PACKAGE_V2" && (finalPayment.postCommitmentRoomIncrease || 0) > 0 && <div className="flex justify-between gap-4 text-xs text-[#66727C]"><span>{localize("Trong đó: tăng tiền phòng sau cam kết", "Included: room-price increase after commitment")}</span><span className="font-semibold">{formatVND(finalPayment.postCommitmentRoomIncrease || 0)}</span></div>}
                  {(finalPayment.extraGuestCharge || 0) > 0 && (
                    <div className="border-t border-[#B8944F]/25 pt-3 text-[#80632F]">
                      <div className="flex justify-between gap-4"><span className="font-semibold">{localize("Phụ thu khách thêm", "Extra guest charge")}</span><span className="font-bold">+ {formatVND(finalPayment.extraGuestCharge || 0)}</span></div>
                      {(finalPayment.extraGuestLines || []).length > 0 && (
                        <div className="mt-2 space-y-2">
                          {(finalPayment.extraGuestLines || []).map((line) => (
                            <div key={line.reservationRoomTypeId} className="rounded-lg border border-[#B8944F]/20 bg-white/80 px-3 py-2 text-xs text-[#5F5547]">
                              <div className="flex items-start justify-between gap-3">
                                <span className="font-bold text-[#0F2A43]">{localize(line.roomTypeName, line.roomTypeNameEn)}</span>
                                <span className="shrink-0 font-bold text-[#80632F]">{formatVND(line.amount)}</span>
                              </div>
                              <p className="mt-1 leading-5">{localize(
            `${line.roomQuantity} phòng · ${line.actualGuestCount} khách thực tế · giá gồm ${line.includedGuestCapacity} khách · ${line.extraGuestCount} suất × ${line.packageCycles} chu kỳ × ${formatVND(line.extraGuestPricePerCycle)}`,
                                `${line.roomQuantity} rooms · ${line.actualGuestCount} actual guests · ${line.includedGuestCapacity} included · ${line.extraGuestCount} extra × ${line.packageCycles} cycles`,
                              )}</p>
                            </div>
                          ))}
                        </div>
                      )}
                    </div>
                  )}
                  {(finalPayment.addOnServiceAmount || 0) > 0 && <div className="flex justify-between gap-4 text-[#80632F]"><span className="font-semibold">{localize("Dịch vụ thêm", "Add-on services")}</span><span className="font-bold">+ {formatVND(finalPayment.addOnServiceAmount)}</span></div>}
                  {finalPayment.pricingVersion !== "MOTEL_PACKAGE_V2" && <div className="flex justify-between gap-4"><span className="text-[#66727C]">{localize("Phụ phí trả muộn", "Late checkout fee")}</span><span className="font-semibold">+ {formatVND(finalPayment.lateCheckoutFee || 0)}</span></div>}
                  <div className="flex justify-between gap-4"><span className="text-[#66727C]">{localize("Phụ phí khác", "Additional fee")}</span><span className="font-semibold">+ {formatVND(finalPayment.checkoutAdditionalFee || 0)}</span></div>
                  <div className="flex justify-between gap-4 border-t-2 border-[#0F2A43]/15 pt-4"><span className="font-bold text-[#0F2A43]">{localize("Tổng phải trả", "Total due")}</span><span className="text-xl font-extrabold text-[#0F2A43]">{formatVND(finalPayment.totalAmount)}</span></div>
                </div>
              </div>
              <div className="space-y-4">
                {finalPayment.refundPending ? (
                  <div className="rounded-xl border border-amber-300 bg-amber-50 p-5 text-amber-950">
                    {checkoutReview}
                    {finalPayment.qrMismatch && <p className="mb-2 text-sm font-bold">{localize(
                      "Chờ đối soát · Tiền đã nhận chưa khớp lệnh QR.", "Reconciliation pending · The receipt does not match the QR order.")}</p>}
                    {finalPayment.qrMismatch && finalPayment.paidAmount > finalPayment.totalAmount && (
                      <dl className="mb-3 space-y-1 text-sm tabular-nums">
                        <div className="flex flex-wrap justify-between gap-x-2">
                          <dt>{localize("Đã cấn vào chi phí", "Applied to charges")}</dt>
                          <dd className="font-bold">{formatVND(finalPayment.totalAmount)}</dd>
                        </div>
                        <div className="flex flex-wrap justify-between gap-x-2">
                          <dt>{localize("Khách đã trả trước dư", "Guest credit")}</dt>
                          <dd className="font-bold">{formatVND(finalPayment.paidAmount - finalPayment.totalAmount)}</dd>
                        </div>
                        <div className="pt-1"><dt className="sr-only">{localize("Lưu ý", "Note")}</dt>
                          <dd>{localize("Khoản trả trước vẫn nằm trên đơn và được trừ vào chi phí phát sinh.",
                            "The credit remains on this stay for additional charges.")}</dd>
                        </div>
                      </dl>
                    )}
                    {finalPayment.reservedRefundAmount > 0 && <p className="font-bold">{localize("Đang chờ hoàn tiền", "Refund pending")} · {formatVND(finalPayment.reservedRefundAmount)}</p>}
                    {finalPayment.uncoveredRefundAmount > 0 && <p className="font-bold">{localize("Cần lập lại khoản hoàn", "Refund needs reissuing")} · {formatVND(finalPayment.uncoveredRefundAmount)}</p>}
                    <p className="mt-2 text-sm">{localize("Tạm dừng thu thêm. Hãy xử lý khoản hoàn và kiểm tra lại số dư trước khi trả phòng.", "Collection is paused. Resolve the refund and recheck the balance before checkout.")}</p>
                  </div>
                ) : <>
                <div className="rounded-xl border border-[#0F2A43]/10 p-5"><p className="text-sm text-[#66727C]">{localize("Khách đã thanh toán", "Guest paid")}</p><p className="mt-1 text-2xl font-extrabold tabular-nums text-[#0F2A43]">{formatVND(finalPayment.paidAmount)}</p></div>
                <div className={`rounded-xl border p-5 ${finalPayment.remainingAmount > 0 ? "border-rose-200 bg-rose-50" : (finalPayment.refundableAmount || 0) > 0 ? "border-emerald-200 bg-emerald-50" : "border-emerald-200 bg-emerald-50"}`}>
                  <p className={`text-sm font-bold ${finalPayment.remainingAmount > 0 ? "text-rose-700" : "text-emerald-700"}`}>{finalPayment.remainingAmount > 0 ? localize("Còn phải thu", "Outstanding balance") : (finalPayment.refundableAmount || 0) > 0 ? localize("Khách đã trả trước dư", "Guest credit") : localize("Đã thanh toán đủ", "Paid in full")}</p>
                  <p className={`mt-1 text-3xl font-extrabold tabular-nums ${finalPayment.remainingAmount > 0 ? "text-rose-700" : "text-emerald-700"}`}>{formatVND(finalPayment.remainingAmount > 0 ? finalPayment.remainingAmount : finalPayment.refundableAmount || 0)}</p>
                  <p className="mt-2 text-xs leading-5 text-[#66727C]">{finalPayment.remainingAmount > 0 ? localize("Thu đủ khoản còn thiếu trước khi trả phòng.", "Collect the remaining balance before checkout.") : (finalPayment.refundableAmount || 0) > 0 ? localize("Khoản này được trừ vào chi phí phát sinh và đối soát khi trả phòng.", "Applied to new charges and settled at checkout.") : localize("Không còn khoản phải thu hoặc phải hoàn.", "No payment or refund remains.")}</p>
                </div>
                </>}
              </div>
            </div>
            {!finalPayment.refundPending && !finalPayment.roomFolioInProgress && (
              <div className="mx-6 mb-5 rounded-xl border border-[#0F2A43]/10 bg-[#FBFAF6] p-4 text-[#0F2A43]">
                <p className="text-sm font-bold">{finalPayment.remainingAmount > 0
                  ? localize("Còn thiếu tiền", "Outstanding balance") + " · " + formatVND(finalPayment.remainingAmount)
                  : localize("Thu thêm", "Collect more")}</p>
                <p className="mt-1 text-sm">{localize("Chọn phương thức để thu tiền hoặc nhận thêm tiền trả trước.",
                  "Choose a method to collect a payment or take an advance.")}</p>
                {cashierShiftRequired ? (
                  <div className="mt-3 rounded-lg border border-amber-300 bg-amber-50 p-3">
                    <p className="text-xs font-bold text-amber-900">{localize("Bạn chưa vào ca làm việc", "You have not checked in")}</p>
                    <p className="mt-1 text-xs leading-5 text-amber-800">{localize("Hãy vào ca theo lịch được phân công. Hệ thống sẽ tự mở ca thu ngân. Sau đó, quay lại đơn và chọn Thu tiền mặt.", "Check in for your assigned shift. Your cashier shift will open automatically. Then return to the reservation and select Collect cash.")}</p>
                    <div className="mt-3 flex flex-wrap gap-2">
                      <Link href="/dashboard/work-schedules" className="inline-flex min-h-10 items-center rounded-lg bg-[#0F2A43] px-4 text-xs font-bold text-white transition hover:bg-[#173D5F]">
                        {localize("Check-in ca làm việc", "Check in to work shift")}
                      </Link>
                      <button type="button" disabled={isActionLoading} onClick={() => void openTender("CASH")} className="min-h-10 rounded-lg border border-amber-400 bg-white px-4 text-xs font-bold text-amber-900 transition hover:bg-amber-100 disabled:opacity-60">
                        {localize("Đã mở ca · thử lại", "Shift opened · retry")}
                      </button>
                    </div>
                  </div>
                ) : (
                  <CheckoutTenderActions disabled={isActionLoading || !operatorScope} pending={finalPayment.paymentPending}
                    qrLabel={localize("Thanh toán QR", "QR payment")}
                    onCash={() => void openTender("CASH")} onQr={() => void openTender("SEPAY")} />
                )}
              </div>
            )}
            {finalPayment.reconciliationStatus === "MISMATCH" && (
              <div className="mx-6 mb-5 rounded-xl border border-[#0F2A43]/10 bg-[#FBFAF6] p-4">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div><p className="text-xs font-black uppercase tracking-[0.14em] text-[#80632F]">{localize("Xử lý theo nguyên nhân", "Resolve the cause")}</p><p className="mt-1 text-sm text-[#66727C]">{localize("Hệ thống sẽ tự đối soát lại sau khi bạn xử lý các khoản còn vướng.", "Complete the real business operation first; reconciliation refreshes automatically.")}</p></div>
                  {(finalPayment.paymentPending || finalPayment.refundPending) && <button type="button" disabled={isActionLoading} onClick={() => void openFinalPayment(selectedReservation)} className="min-h-10 rounded-lg border border-[#0F2A43]/20 bg-white px-4 text-xs font-bold text-[#0F2A43] hover:border-[#B8944F] disabled:opacity-50">{localize("Kiểm tra lại trạng thái", "Refresh status")}</button>}
                </div>
                <div className="mt-4 grid gap-3 sm:grid-cols-2">
                  {finalPayment.roomFolioInProgress && <div className="rounded-xl border border-amber-200 bg-amber-50 p-4 sm:col-span-2">
                    <p className="text-sm font-bold">{localize("Đang thu tiền trên phiếu từng căn", "Room folio payment in progress")}</p>
                    <button type="button" className="mt-2 min-h-10 rounded-lg border border-[#0F2A43] bg-white px-4 text-xs font-bold"
                      onClick={() => { setDepartureTarget(selectedReservation); setSelectedReservation(null); setFinalPayment(null); }}>
                      {localize("Mở phiếu đang xử lý", "Open active room folio")}
                    </button>
                  </div>}
                  {!(finalPayment.qrMismatch && finalPayment.reservedRefundAmount > 0) && (finalPayment.refundableAmount || 0) > 0 && <div className="rounded-xl border border-emerald-200 bg-emerald-50 p-4"><p className="text-sm font-bold text-emerald-800">{localize("Khi trả phòng · Cần hoàn lại", "Refund at checkout")}: {formatVND(finalPayment.refundableAmount)}</p><p className="mt-1 text-xs leading-5 text-emerald-700">{localize("Chỉ xử lý khoản dư khi khách thực sự trả phòng.", "Settle the remaining credit when the guest checks out.")}</p><button type="button" disabled={isActionLoading} onClick={handleCheckoutRefund} className="mt-3 min-h-10 rounded-lg bg-emerald-700 px-4 text-xs font-bold text-white hover:bg-emerald-800 disabled:opacity-50">{localize("Xử lý hoàn tiền", "Process refund")}</button></div>}
                  {finalPayment.paymentPending && <div className="rounded-xl border border-sky-200 bg-sky-50 p-4"><p className="text-sm font-bold text-sky-900">{localize("Giao dịch đang chờ xác nhận", "Payment is pending")}</p><p className="mt-1 text-xs leading-5 text-sky-800">{localize("Hãy chờ hệ thống xác nhận hoặc kiểm tra giao dịch SePay trước khi thu tiếp.", "Wait for confirmation or check the pending SePay transaction before collecting again.")}</p></div>}
                  <div className="rounded-xl border border-orange-200 bg-orange-50/60 p-4">
                    <p className="text-sm font-bold text-orange-900">
                      {localize("Có phụ phí phát sinh?", "Is there an additional charge?")}
                    </p>
                    <p className="mt-1 text-xs leading-5 text-orange-800">
                      {localize(
                        "Thêm khoản phí dịch vụ, hư hỏng hoặc chi phí phát sinh chưa được ghi nhận và nêu rõ lý do. Hệ thống sẽ tự đối soát lại sau khi lưu.",
                        "Add any unrecorded service, damage, or incidental charge and document the reason. The system will reconcile again after saving.",
                      )}
                    </p>
                    <button type="button" disabled={isActionLoading} onClick={()=>openCheckoutAdditionalFee()} className="mt-3 min-h-10 rounded-lg border border-orange-400 bg-white px-4 text-xs font-bold text-orange-900 hover:bg-orange-100 disabled:opacity-50">
                      {localize("Thêm phụ phí", "Add fee")}
                    </button>
                  </div>
                </div>
                <div className="mt-4 border-t border-[#0F2A43]/10 pt-3 text-right"><button type="button" disabled={isActionLoading} onClick={openCheckoutEscalation} className="min-h-10 rounded-lg px-3 text-xs font-bold text-[#66727C] underline decoration-dotted underline-offset-4 hover:bg-amber-50 hover:text-amber-900 disabled:opacity-50">{localize("Vẫn lệch do lỗi kỹ thuật? Gửi quản trị viên kiểm tra", "Still mismatched due to a technical issue? Request an administrator review")}</button></div>
              </div>
            )}
            <div className="flex flex-wrap justify-end gap-3 border-t border-[#0F2A43]/10 px-6 py-4">
              {finalPayment.reconciliationStatus === "MATCHED" && <><button disabled={isActionLoading} onClick={()=>openCheckoutAdditionalFee()} className="min-h-11 rounded-lg border border-orange-300 bg-orange-50 px-5 py-3 text-xs font-bold uppercase tracking-wider text-orange-800 hover:bg-orange-100 disabled:opacity-50">{localize("Thêm / sửa phụ phí", "Add / edit fee")}</button><button disabled={isActionLoading} onClick={handleCheckOut} className="rounded-xl bg-rose-700 px-5 py-3 text-xs font-bold uppercase tracking-wider text-white shadow-sm hover:bg-rose-800 hover:shadow-md active:scale-[0.98] disabled:cursor-not-allowed disabled:opacity-50">{localize("Hoàn tất trả phòng", "Complete checkout")}</button></>}
              {finalPayment.reconciliationStatus === "MISMATCH" && <button type="button" disabled={isActionLoading} onClick={() => void openFinalPayment(selectedReservation)} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-xs font-bold uppercase tracking-wider text-[#0F2A43] hover:bg-[#F1F0EA] disabled:opacity-50">{localize("Đối soát lại", "Recheck")}</button>}
            </div>
            </>}
          </section>
        </ViewportModal>
      )}

      {selectedReservation && finalPayment && isChargeBreakdownOpen && (
        <ViewportModal
          open
          onClose={() => setIsChargeBreakdownOpen(false)}
          labelledBy="checkout-charge-breakdown-title"
          panelClassName="max-w-4xl"
          zIndexClassName="z-[92]"
          testId="checkout-charge-breakdown-modal"
        >
          <section className="flex min-h-0 flex-1 flex-col bg-[#FBFAF6]">
            <header className="flex items-start justify-between gap-4 border-b border-[#0F2A43]/10 px-5 py-5 sm:px-6">
              <div>
                <p className="text-[10px] font-bold uppercase tracking-[0.18em] text-[#80632F]">{localize("Giải thích chi phí lưu trú", "Stay charge explanation")}</p>
                <h2 id="checkout-charge-breakdown-title" className="mt-1 font-serif text-2xl font-bold text-[#0F2A43]">{localize("Cách tính tiền phòng", "Room charge calculation")}</h2>
                <p className="mt-1 text-sm leading-6 text-[#66727C]">{selectedReservation.reservationCode} · {localize("tính đến thời điểm đối soát hiện tại", "calculated through the current reconciliation time")}</p>
              </div>
              <button type="button" onClick={() => setIsChargeBreakdownOpen(false)} aria-label={localize("Đóng chi tiết chi phí", "Close charge details")} className="flex h-11 w-11 shrink-0 items-center justify-center rounded-full border border-[#0F2A43]/15 bg-white text-xl text-[#0F2A43] transition hover:border-[#B8944F] hover:bg-[#F0EADF]">×</button>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 space-y-5 overflow-y-auto px-5 py-5 sm:px-6">
              <div className="grid gap-3 rounded-xl border border-[#B8944F]/30 bg-[#F0EADF]/70 p-4 text-sm sm:grid-cols-3">
                <div><p className="text-[10px] font-bold uppercase tracking-wider text-[#66727C]">{localize("Nhận phòng thực tế", "Actual check-in")}</p><p className="mt-1 font-bold text-[#0F2A43]">{selectedReservation.actualCheckIn ? new Date(selectedReservation.actualCheckIn).toLocaleString(localeTag) : localize("Chưa ghi nhận", "Not recorded")}</p></div>
                <div><p className="text-[10px] font-bold uppercase tracking-wider text-[#66727C]">{localize("Thời điểm đang tính", "Calculated through")}</p><p className="mt-1 font-bold text-[#0F2A43]">{finalPayment.calculatedAt ? new Date(finalPayment.calculatedAt).toLocaleString(localeTag) : formatDate(selectedReservation.actualCheckOut || selectedReservation.checkOut)}</p></div>
                <div><p className="text-[10px] font-bold uppercase tracking-wider text-[#66727C]">{localize("Tiền phòng thực tế", "Actual room charge")}</p><p className="mt-1 text-lg font-black tabular-nums text-[#80632F]">{formatVND(finalPayment.roomCharge)}</p></div>
              </div>

              {(finalPayment.roomChargeLines || []).length > 0 ? (
                <div className="space-y-4">
                  {(finalPayment.roomChargeLines || []).map((line) => (
                    <article key={line.reservationRoomTypeId} className="overflow-hidden rounded-xl border border-[#0F2A43]/12 bg-white">
                      <div className="flex flex-wrap items-start justify-between gap-3 border-b border-[#0F2A43]/10 bg-[#F1F0EA] px-4 py-3">
                        <div><h3 className="font-bold text-[#0F2A43]">{localize(line.roomTypeName, line.roomTypeNameEn)} × {line.roomQuantity}</h3><p className="mt-1 text-xs text-[#66727C]">{line.actualGuestCount} {localize("khách thực tế", "actual guests")} · {Math.floor(line.billableMinutes / 60)}h {line.billableMinutes % 60}m</p></div>
                        <div className="text-right"><span className="inline-flex rounded-full border border-[#B8944F]/50 bg-white px-2.5 py-1 text-[10px] font-black uppercase tracking-wider text-[#80632F]">{stayPackageLabel(line.appliedPackage, localize)}</span><p className="mt-1 font-black tabular-nums text-[#0F2A43]">{formatVND(line.amount)}</p></div>
                      </div>
                      <p className="border-b border-[#0F2A43]/8 bg-[#FBFAF6] px-4 py-2 text-xs leading-5 text-[#66727C]">{pricingReasonLabel(line.transitionReason, localize)}</p>
                      <div className="divide-y divide-[#0F2A43]/8">
                        {groupConsecutiveChargeCycles(line.cycles).map(({ cycles }) => {
                          const cycle = cycles[0];
                          const lastCycle = cycles.at(-1) || cycle;
                          const grouped = cycles.length > 1;
                          const groupAmount = cycles.reduce((sum, item) => sum + item.amount, 0);
                          return (
                            <div key={`${line.reservationRoomTypeId}-${cycle.sequence}`} className="grid gap-3 px-4 py-3 text-sm sm:grid-cols-[1fr_auto]">
                              <div>
                                <p className="font-bold text-[#0F2A43]">
                                  {grouped
                                    ? localize(`Chu kỳ ${cycle.sequence}–${lastCycle.sequence} · ${cycles.length} lần ${stayPackageLabel(cycle.appliedPackage, localize).toLowerCase()}`, `Cycles ${cycle.sequence}–${lastCycle.sequence} · ${cycles.length} ${stayPackageLabel(cycle.appliedPackage, localize).toLowerCase()} cycles`)
                                    : `${localize("Chu kỳ", "Cycle")} ${cycle.sequence} · ${stayPackageLabel(cycle.appliedPackage, localize)}`}
                                </p>
                                <p className="mt-1 text-xs leading-5 text-[#66727C]">{new Date(cycle.billableStart).toLocaleString(localeTag)} → {new Date(lastCycle.billableEnd).toLocaleString(localeTag)} · {grouped ? `${cycles.length} × ` : ""}{Math.floor(cycle.billableMinutes / 60)}h {cycle.billableMinutes % 60}m</p>
                                <p className="mt-1 text-xs font-semibold leading-5 text-[#5F5547]">{cycleFormula(line, cycle, localize)}{grouped ? ` × ${cycles.length}` : ""}</p>
                                <p className="mt-1 text-[11px] leading-5 text-[#66727C]">{pricingReasonLabel(cycle.transitionReason, localize)}</p>
                                {line.graceMinutes > 0 && cycle.chargedExtraUnits > 0 && <p className="mt-1 text-[11px] leading-5 text-emerald-700">{localize(`Đã áp dụng ${line.graceMinutes} phút ân hạn trước khi làm tròn phần thời gian phát sinh.`, `${line.graceMinutes} grace minutes were applied before rounding the extra stay.`)}</p>}
                                {cycle.includedCheckout && <p className="mt-1 text-xs text-[#66727C]">{localize(grouped ? "Toàn bộ khoảng được tính đến" : "Gói bao gồm đến", grouped ? "Grouped period calculated through" : "Package includes through")}: {new Date(lastCycle.includedCheckout || lastCycle.billableEnd).toLocaleString(localeTag)}{cycle.chargedExtraUnits > 0 ? ` · ${localize("phát sinh", "extra units")}: ${cycle.chargedExtraUnits}` : ""}</p>}
                                {grouped && (
                                  <details className="mt-2 rounded-lg border border-[#0F2A43]/10 bg-[#FBFAF6] px-3 py-2 text-xs text-[#66727C]">
                                    <summary className="cursor-pointer font-bold text-[#0F2A43]">{localize("Xem mốc từng chu kỳ", "Show every cycle boundary")}</summary>
                                    <ol className="mt-2 space-y-1">
                                      {cycles.map((item) => <li key={item.sequence}>{localize("Chu kỳ", "Cycle")} {item.sequence}: {new Date(item.billableStart).toLocaleString(localeTag)} → {new Date(item.billableEnd).toLocaleString(localeTag)}</li>)}
                                    </ol>
                                  </details>
                                )}
                              </div>
                              <div className="text-right text-xs text-[#66727C]"><p>{formatVND(cycle.unitPrice)} × {cycle.roomQuantity} {localize("phòng", "rooms")}{grouped ? ` × ${cycles.length}` : ""}</p><p className="mt-1 text-sm font-bold tabular-nums text-[#0F2A43]">{formatVND(groupAmount)}</p></div>
                            </div>
                          );
                        })}
                        <div className="space-y-2 bg-[#FBFAF6] px-4 py-3 text-sm tabular-nums">
                          <p className="flex justify-between gap-3"><span className="text-[#66727C]">{localize("Cộng các chu kỳ", "Cycle subtotal")}</span><b>{formatVND(line.cycleSubtotal)}</b></p>
                          {line.pricingAdjustment !== 0 && <p className="flex justify-between gap-3 text-[#80632F]"><span>{line.pricingAdjustment > 0 ? localize("Bảo lưu mức giá đã cam kết", "Committed-price floor") : localize("Điều chỉnh giảm theo sử dụng thực tế", "Actual-usage reduction")}</span><b>{line.pricingAdjustment > 0 ? "+ " : "− "}{formatVND(Math.abs(line.pricingAdjustment))}</b></p>}
                          <p className="flex justify-between gap-3 border-t border-[#0F2A43]/10 pt-2 font-bold text-[#0F2A43]"><span>{localize("Tiền phòng của hạng", "Room-type total")}</span><span>{formatVND(line.amount)}</span></p>
                        </div>
                      </div>
                    </article>
                  ))}
                </div>
              ) : (
                <p className="rounded-xl border border-[#0F2A43]/10 bg-white p-4 text-sm leading-6 text-[#66727C]">{localize("Đơn tương thích cũ chỉ lưu tổng tiền phòng, không có dữ liệu chu kỳ chi tiết để hiển thị. Tổng đã ghi nhận vẫn được giữ nguyên.", "This legacy-compatible reservation stores only the room total, so cycle-level details are unavailable. The recorded total remains unchanged.")}</p>
              )}

              <section className="rounded-xl border border-[#0F2A43]/10 bg-white p-4">
                <h3 className="font-bold text-[#0F2A43]">{localize("Cộng thành tổng nghĩa vụ", "How the total is formed")}</h3>
                <div className="mt-3 grid gap-2 text-sm tabular-nums sm:grid-cols-2">
                  <p className="flex justify-between gap-3"><span className="text-[#66727C]">{localize("Tiền phòng thực tế", "Actual room charge")}</span><b>{formatVND(finalPayment.roomCharge)}</b></p>
                  <p className="flex justify-between gap-3"><span className="text-[#66727C]">{localize("Phụ thu khách thêm", "Extra guest charge")}</span><b>{formatVND(finalPayment.extraGuestCharge || 0)}</b></p>
                  <p className="flex justify-between gap-3"><span className="text-[#66727C]">{localize("Dịch vụ đã xác nhận", "Confirmed services")}</span><b>{formatVND(finalPayment.addOnServiceAmount || 0)}</b></p>
                  <p className="flex justify-between gap-3"><span className="text-[#66727C]">{localize("Phụ phí khác", "Other charges")}</span><b>{formatVND(finalPayment.checkoutAdditionalFee || 0)}</b></p>
                  <p className="flex justify-between gap-3 border-t border-[#0F2A43]/10 pt-3 font-bold text-[#0F2A43] sm:col-span-2"><span>{localize("Tổng phải trả", "Total due")}</span><span className="text-lg">{formatVND(finalPayment.totalAmount)}</span></p>
                </div>
              </section>
              <p className="rounded-lg border border-sky-200 bg-sky-50 px-4 py-3 text-xs leading-5 text-sky-900">{localize("Đây là bản giải thích chỉ đọc. Khi bấm Hoàn tất trả phòng, backend vẫn tính lại trong transaction để tránh sai lệch nếu vừa có thanh toán, dịch vụ hoặc phụ phí mới.", "This is a read-only explanation. Checkout recalculates transactionally to prevent stale totals after new payments, services, or charges.")}</p>
            </div>
            <footer className="flex justify-end border-t border-[#0F2A43]/10 px-5 py-4 sm:px-6"><button type="button" onClick={() => setIsChargeBreakdownOpen(false)} className="min-h-11 rounded-lg bg-[#0F2A43] px-5 text-sm font-bold text-white hover:bg-[#091E30]">{localize("Đã hiểu", "Done")}</button></footer>
          </section>
        </ViewportModal>
      )}

      {isRefundFeeOpen && selectedReservation && finalPayment && (
        <ViewportModal open onClose={closeCheckoutFee} labelledBy="refund-fee-title" busy={isActionLoading} panelClassName="max-w-lg" testId="refund-fee-modal">
          <section className="flex min-h-0 flex-1 flex-col">
            <header className="border-b border-[#0F2A43]/10 px-6 py-5">
              <p className="text-xs font-bold uppercase tracking-[0.16em] text-orange-700">{localize("Đối soát trước trả phòng", "Pre-checkout reconciliation")}</p>
              <h2 id="refund-fee-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Thêm hoặc điều chỉnh phụ phí", "Add or adjust additional fee")}</h2>
              <p className="mt-1 text-sm text-[#66727C]">{localize("Đơn", "Reservation")} {selectedReservation.reservationCode}. {localize("Giá trị mới sẽ thay thế phụ phí hiện tại và được dùng để đối soát tổng chi phí.", "The new amount replaces the current additional fee and is used to reconcile the total charge.")}</p>
            </header>

            <div className="lux-scrollbar min-h-0 flex-1 space-y-5 overflow-y-auto px-6 py-5">
              <label className="block text-sm font-semibold text-[#0F2A43]">
                {localize("Tổng phụ phí áp dụng", "Total additional fee")} (VND)
                <div className="relative mt-2">
                  <input
                    autoFocus
                    inputMode="numeric"
                    value={refundAdditionalFee}
                    onChange={(event) => {
                      setRefundAdditionalFee(event.target.value.replace(/[^0-9]/g, ""));
                      setRefundFeeError("");
                    }}
                    className="min-h-11 w-full rounded-lg border border-[#0F2A43]/15 px-4 pr-14 text-right text-lg font-bold tabular-nums outline-none focus:border-[#B8944F] focus:ring-2 focus:ring-[#B8944F]/25"
                    aria-invalid={Boolean(refundFeeError)}
                    aria-describedby="refund-fee-help"
                  />
                  <span className="pointer-events-none absolute right-4 top-1/2 -translate-y-1/2 text-sm font-semibold text-[#66727C]">đ</span>
                </div>
                <span id="refund-fee-help" className="mt-1.5 block text-xs font-normal text-[#66727C]">{localize("Nhập tổng phụ phí của đơn; nhập 0 để bỏ khoản phụ phí hiện tại.", "Enter the reservation's total additional fee; enter 0 to remove the current fee.")}</span>
              </label>

              <label className="block text-sm font-semibold text-[#0F2A43]">
                {localize("Loại điều chỉnh", "Adjustment reason")} *
                <select value={refundFeeReasonCode} onChange={(event) => { setRefundFeeReasonCode(event.target.value); setRefundFeeError(""); }} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm outline-none focus:border-[#B8944F]">
                  <option value="LATE_SERVICE_CHARGE">{localize("Phụ phí dịch vụ phát sinh", "Additional service charge")}</option>
                  <option value="DAMAGE_CHARGE">{localize("Phí hư hỏng / thất lạc", "Damage or loss charge")}</option>
                  <option value="CORRECT_WRONG_FEE">{localize("Sửa phụ phí nhập sai", "Correct an incorrect fee")}</option>
                  <option value="OTHER_DOCUMENTED_FEE">{localize("Khoản phí khác có chứng từ", "Other documented fee")}</option>
                </select>
              </label>
              <label className="block text-sm font-semibold text-[#0F2A43]">
                {localize("Ghi chú điều chỉnh", "Adjustment note")} *
                <textarea rows={3} maxLength={500} value={refundFeeReason} onChange={(event) => { setRefundFeeReason(event.target.value); setRefundFeeError(""); }} placeholder={localize("Mô tả khoản phí, căn cứ và người xác nhận", "Describe the charge, evidence, and approver")} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 px-3 py-2 text-sm outline-none focus:border-[#B8944F]" />
              </label>

              {(() => {
                const nextTotal = finalPayment.totalAmount - (finalPayment.checkoutAdditionalFee || 0) + Number(refundAdditionalFee || 0);
                const difference = finalPayment.paidAmount - nextTotal;
                const privateSurplus = finalPayment.privateSurplus ?? 0;
                const due = Math.max(0, privateSurplus - difference);
                const surplus = Math.max(privateSurplus, difference);
                return <div className="grid grid-cols-2 gap-3 rounded-xl bg-[#F1F0EA] p-4">
                  <div><p className="text-xs text-[#66727C]">Tổng sau phụ phí</p><p className="mt-1 font-bold tabular-nums text-[#0F2A43]">{formatVND(nextTotal)}</p></div>
                  <div className="text-right"><p className="text-xs text-[#66727C]">Kết quả dự kiến</p><p className={`mt-1 font-bold tabular-nums ${difference > 0 ? "text-emerald-700" : difference < 0 ? "text-rose-700" : "text-[#0F2A43]"}`}>{finalPayment.refundPending
                    ? localize("Chờ xử lý khoản hoàn", "Pending refund review")
                    : privateSurplus > 0 ? <>
                        <span className="block text-rose-700">{localize("Còn thu","Due")} {formatVND(due)}</span>
                        <span className="block text-amber-800">{localize("Dư cần xử lý","Credit to resolve")} {formatVND(surplus)}</span>
                      </>
                    : difference > 0 ? localize("Hoàn", "Refund") + " " + formatVND(difference)
                    : difference < 0 ? localize("Thu thêm", "Collect") + " " + formatVND(-difference)
                    : localize("Đã cân bằng", "Balanced")}</p></div>
                </div>;
              })()}

              {refundFeeError && <p className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm font-medium text-rose-700" role="alert">{refundFeeError}</p>}
            </div>

            <footer className="flex flex-col-reverse gap-3 border-t border-[#0F2A43]/10 px-6 py-4 sm:flex-row sm:justify-end">
              <button type="button" disabled={isActionLoading} onClick={closeCheckoutFee} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] hover:bg-[#F1F0EA] disabled:opacity-50">{localize("Hủy", "Cancel")}</button>
              <button type="button" disabled={isActionLoading} onClick={handleCheckoutAdditionalFee} className="min-h-11 rounded-lg bg-[#0F2A43] px-5 text-sm font-bold text-white hover:bg-[#091E30] disabled:opacity-50">{isActionLoading ? localize("Đang lưu...", "Saving...") : localize("Lưu và đối soát lại", "Save and reconcile")}</button>
            </footer>
          </section>
        </ViewportModal>
      )}

      {isCheckoutEscalationOpen && selectedReservation && finalPayment && (
        <ViewportModal open onClose={() => setIsCheckoutEscalationOpen(false)} labelledBy="checkout-escalation-title" busy={isActionLoading} panelClassName="max-w-lg" testId="checkout-escalation-modal">
          <section className="flex min-h-0 flex-1 flex-col">
            <header className="border-b border-[#0F2A43]/10 bg-amber-50 px-6 py-5">
              <p className="text-xs font-bold uppercase tracking-[0.16em] text-amber-800">{localize("Ngoại lệ kỹ thuật", "Technical exception")}</p>
              <h2 id="checkout-escalation-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Yêu cầu quản trị viên kiểm tra đối soát", "Request an administrator review")}</h2>
              <p className="mt-1 text-sm leading-5 text-[#66727C]">{localize("Yêu cầu chỉ lưu kết quả đối soát và lý do. Đơn vẫn đang lưu trú, công nợ được giữ nguyên.", "Only the reconciliation details and reason are saved. The guest remains checked in and the balance stays unchanged.")}</p>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 space-y-4 overflow-y-auto px-6 py-5">
              <div className="grid grid-cols-2 gap-3 rounded-xl bg-[#F1F0EA] p-4 text-sm"><div><p className="text-xs text-[#66727C]">{finalPayment.refundPending ? localize("Tạm tính sau hoàn", "Projected after refund") : localize("Đã thu", "Collected")}</p><p className="mt-1 font-bold tabular-nums text-[#0F2A43]">{formatVND(finalPayment.paidAmount)}</p></div><div className="text-right"><p className="text-xs text-[#66727C]">{localize("Tổng hóa đơn", "Bill total")}</p><p className="mt-1 font-bold tabular-nums text-[#0F2A43]">{formatVND(finalPayment.totalAmount)}</p></div></div>
              <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Nhóm lỗi", "Issue type")} *<select autoFocus value={checkoutEscalationForm.reasonCode} onChange={(event) => setCheckoutEscalationForm((current) => ({ ...current, reasonCode: event.target.value }))} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm outline-none focus:border-[#B8944F]">{Object.keys(checkoutIssueLabels).map(code => <option key={code} value={code}>{checkoutIssue(code, localize)}</option>)}</select></label>
              <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Đã kiểm tra và phát hiện", "Investigation note")} *<textarea rows={4} maxLength={1000} value={checkoutEscalationForm.note} onChange={(event) => { setCheckoutEscalationForm((current) => ({ ...current, note: event.target.value })); setCheckoutEscalationError(""); }} placeholder={localize("Nêu giao dịch thu, hoàn tiền liên quan và các bước đã thử", "Describe related events/payments/refunds and normal fixes already attempted")} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 px-3 py-2 text-sm outline-none focus:border-[#B8944F]" /></label>
              {checkoutEscalationError && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 p-3 text-sm font-semibold text-rose-700">{checkoutEscalationError}</p>}
            </div>
            <footer className="flex flex-col-reverse gap-3 border-t border-[#0F2A43]/10 px-6 py-4 sm:flex-row sm:justify-end"><button type="button" disabled={isActionLoading} onClick={() => setIsCheckoutEscalationOpen(false)} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] disabled:opacity-50">{localize("Quay lại đối soát", "Back")}</button><button type="button" disabled={isActionLoading || !checkoutEscalationForm.note.trim()} onClick={() => void submitCheckoutEscalation()} className="min-h-11 rounded-lg bg-amber-700 px-5 text-sm font-bold text-white hover:bg-amber-800 disabled:opacity-50">{isActionLoading ? localize("Đang gửi...", "Sending...") : localize("Gửi cho quản trị viên", "Send to administrator")}</button></footer>
          </section>
        </ViewportModal>
      )}

      {roomHoldReleaseTarget && (
        <ViewportModal open onClose={() => setRoomHoldReleaseTarget(null)} labelledBy="room-hold-release-title" busy={isActionLoading} panelClassName="max-w-lg" testId="room-hold-release-modal">
          <section className="flex min-h-0 flex-1 flex-col">
            <header className="border-b border-[#0F2A43]/10 px-6 py-5">
              <p className="text-xs font-bold uppercase tracking-[0.14em] text-orange-700">RoomHold</p>
              <h2 id="room-hold-release-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Nhả giữ phòng thủ công", "Release room hold manually")}</h2>
              <p className="mt-1 text-sm text-[#66727C]">{roomHoldReleaseTarget.reservationCode} · {localize("chỉ áp dụng cho hold ACTIVE, chưa chuyển thành booking đã thanh toán.", "only applies to an ACTIVE hold that has not been converted by payment.")}</p>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 space-y-4 overflow-y-auto px-6 py-5">
              <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Mã lý do", "Reason code")} *<select data-modal-autofocus value={roomHoldReleaseReasonCode} onChange={(event) => { setRoomHoldReleaseReasonCode(event.target.value); setRoomHoldReleaseError(""); }} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm outline-none focus:border-[#B8944F]"><option value="CUSTOMER_ABANDONED_PAYMENT">Khách không tiếp tục thanh toán</option><option value="DUPLICATE_RESERVATION">Reservation tạo trùng</option><option value="INCORRECT_DATES_OR_ROOM_TYPE">Sai ngày hoặc hạng phòng</option><option value="OPERATIONAL_CORRECTION">Điều chỉnh vận hành có phê duyệt</option></select></label>
              <label className="block text-sm font-semibold text-[#0F2A43]">{localize("Ghi chú cụ thể", "Detailed note")} *<textarea rows={4} maxLength={500} value={roomHoldReleaseNote} onChange={(event) => { setRoomHoldReleaseNote(event.target.value); setRoomHoldReleaseError(""); }} placeholder={localize("Nêu căn cứ đã kiểm tra trước khi nhả phòng", "Describe what was checked before releasing inventory")} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 px-3 py-2 text-sm outline-none focus:border-[#B8944F]" /></label>
              <p className="rounded-lg bg-orange-50 p-3 text-xs leading-5 text-orange-900">{localize("Hệ thống sẽ kiểm tra lại trạng thái dưới transaction. Hold đã CONVERTED sẽ bị từ chối, không thể nhả bằng nút này.", "The backend revalidates the state in a transaction. A CONVERTED hold is rejected and cannot be released here.")}</p>
              {roomHoldReleaseError && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 p-3 text-sm font-semibold text-rose-700">{roomHoldReleaseError}</p>}
            </div>
            <footer className="flex justify-end gap-3 border-t border-[#0F2A43]/10 px-6 py-4"><button type="button" disabled={isActionLoading} onClick={() => setRoomHoldReleaseTarget(null)} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43]">{localize("Đóng", "Close")}</button><button type="button" disabled={isActionLoading || !roomHoldReleaseNote.trim()} onClick={() => void submitRoomHoldRelease()} className="min-h-11 rounded-lg bg-orange-700 px-5 text-sm font-bold text-white disabled:opacity-50">{isActionLoading ? localize("Đang xử lý...", "Processing...") : localize("Xác nhận nhả hold", "Confirm release")}</button></footer>
          </section>
        </ViewportModal>
      )}

      {recoveryTarget && <CancellationOperationsModal booking={reservations.find(r => r.id === recoveryTarget.id) || recoveryTarget} admin={isAdmin} onClose={() => setRecoveryTarget(null)}
        bankTickets={new Map(pendingRefunds.filter(reviewOnTicket)
          .map(r=>[r.refundId,()=>{setRecoveryTarget(null);void openManualRefundDetails(r);}]))}
        onChanged={async () => { await Promise.all([loadReservations(), loadPendingRefunds()]); }}/>}
      {cancelTarget && (
        <ViewportModal open onClose={() => setCancelTarget(null)} labelledBy="staff-cancel-title" describedBy="staff-cancel-effect" busy={isActionLoading} panelClassName="max-w-lg" testId="staff-cancel-modal">
          <section className="flex min-h-0 flex-1 flex-col">
            <header className="border-b border-[#0F2A43]/10 px-6 py-5">
              <p className="text-xs font-bold uppercase tracking-[0.14em] text-rose-700">{localize("Hành động của nhân viên / quản trị viên", "Staff / Admin action")}</p>
              <h2 id="staff-cancel-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Hủy đơn", "Cancel reservation")} {cancelTarget.reservationCode}</h2>
              <p id="staff-cancel-effect" className="mt-1 text-sm text-[#66727C]">{localize(
                "Khi bạn xác nhận, đơn chuyển sang “Đã hủy” và phòng có thể được đặt lại ngay.",
                "When you confirm, the reservation is cancelled and the rooms are immediately available to book again.",
              )}</p>
              <p className="mt-2 text-sm text-[#0F2A43]">{cancelTarget.customerName} · {cancelTarget.roomTypes?.map(line => line.roomTypeName + " × " + line.quantity).join(", ")}</p>
              <p className="text-sm">{new Date(cancelTarget.checkIn).toLocaleString("vi-VN")} – {new Date(cancelTarget.checkOut).toLocaleString("vi-VN")}</p>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 space-y-5 overflow-y-auto px-6 py-5">
              <label className="block text-sm font-semibold text-[#0F2A43]">Lý do hủy
                <textarea data-modal-autofocus rows={3} value={cancelReason} onChange={(event) => setCancelReason(event.target.value)} placeholder="Nhập lý do hủy đơn..." className="mt-2 w-full rounded-lg border border-[#0F2A43]/15 px-4 py-3 text-sm font-normal outline-none focus:border-[#B8944F] focus:ring-2 focus:ring-[#B8944F]/20" />
              </label>
              <section className="rounded-xl border border-[#0F2A43]/10 bg-[#FBFAF6] p-4">
                <div className="grid gap-3 sm:grid-cols-3">
                  <div><p className="text-xs font-bold uppercase text-[#66727C]">Đã thu</p><p className="mt-1 font-bold tabular-nums text-[#0F2A43]">{formatVND(cancelTarget.paidAmount || 0)}</p></div>
                  <label className="text-xs font-bold uppercase text-[#66727C]">Tiền phạt
                    <input type="number" min={0} max={cancelTarget.paidAmount || 0} step={1000} value={cancellationPenaltyAmount} onChange={(event) => { const value = event.target.value.replace(/\D/g, ""); setCancellationPenaltyAmount(value); setCancellationPenaltyReasonCode(Number(value || 0) > 0 ? (cancellationPenaltyReasonCode === "NO_PENALTY" ? "LATE_CANCELLATION" : cancellationPenaltyReasonCode) : "NO_PENALTY"); setCancellationPenaltyError(""); }} className="mt-1 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm font-bold tabular-nums text-[#0F2A43] outline-none focus:border-[#B8944F]" />
                  </label>
                  <div><p className="text-xs font-bold uppercase text-[#66727C]">Sẽ hoàn</p><p className="mt-1 font-bold tabular-nums text-emerald-800">{formatVND(Math.max(0, (cancelTarget.paidAmount || 0) - (Number(cancellationPenaltyAmount) || 0)))}</p></div>
                </div>
                {Number(cancellationPenaltyAmount || 0) > 0 && (
                  <div className="mt-4 grid gap-3">
                    <label className="text-sm font-semibold text-[#0F2A43]">Loại chính sách phạt *<select value={cancellationPenaltyReasonCode} onChange={(event) => { setCancellationPenaltyReasonCode(event.target.value); setCancellationPenaltyError(""); }} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm outline-none focus:border-[#B8944F]"><option value="LATE_CANCELLATION">Hủy sát ngày nhận phòng</option><option value="NO_SHOW_POLICY">Chính sách không đến</option><option value="PROPERTY_DAMAGE_OR_COST">Chi phí phát sinh đã xác minh</option><option value="MANUAL_POLICY_EXCEPTION">Ngoại lệ chính sách được phê duyệt</option></select></label>
                    <label className="text-sm font-semibold text-[#0F2A43]">Căn cứ áp dụng *<textarea rows={2} maxLength={500} value={cancellationPenaltyNote} onChange={(event) => { setCancellationPenaltyNote(event.target.value); setCancellationPenaltyError(""); }} placeholder="Nêu điều khoản hoặc căn cứ tính tiền phạt" className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 bg-white px-3 py-2 text-sm outline-none focus:border-[#B8944F]" /></label>
                  </div>
                )}
              </section>
              {Math.max(0, (cancelTarget.paidAmount || 0) - (Number(cancellationPenaltyAmount) || 0)) > 0 && (
                <>
                  <RefundChannelSelector value={refundChannel} onChange={setRefundChannel} localize={localize} />
                  <p role="status" className="rounded-xl border border-[#0F2A43]/10 bg-[#FBFAF6] p-4 text-sm leading-6 text-[#0F2A43]">
                    {refundChannel === "MANUAL_BANK_TRANSFER"
                      ? localize(
                          "Nếu thiếu tài khoản nhận tiền, khoản hoàn sẽ chờ khách bổ sung bằng liên kết trong email hoặc trong mục Đơn của tôi. Khi đã có tài khoản, nhân viên dùng mã QR để chuyển tiền.",
                          "If bank details are missing, the refund waits until the guest adds them via the email link or My bookings. Once the details are available, staff can use the QR code to transfer the money.",
                        )
                      : localize(
                          "Khoản hoàn sẽ chờ giao tiền tại quầy. Bạn có thể đóng cửa sổ hoàn tiền và quay lại sau. Chỉ xác nhận đã giao tiền khi khách đã nhận đủ.",
                          "The refund stays pending until the guest receives the cash at the desk. You can close the refund window and return later. Confirm the handover only after the guest has received the full amount.",
                        )}
                  </p>
                </>
              )}
              {cancellationPenaltyError && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm font-semibold text-rose-700">{cancellationPenaltyError}</p>}
            </div>
            <footer className="flex justify-end gap-3 border-t border-[#0F2A43]/10 px-6 py-4">
              <button type="button" disabled={isActionLoading} onClick={() => setCancelTarget(null)} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43]">{localize("Đóng", "Close")}</button>
              <button type="button" disabled={isActionLoading || !cancelReason.trim()} onClick={handleStaffCancel} className="min-h-11 rounded-lg bg-rose-700 px-5 text-sm font-bold text-white disabled:opacity-50">
                {isActionLoading ? localize("Đang xử lý...", "Processing...") : localize("Xác nhận hủy đơn", "Confirm cancellation")}
              </button>
            </footer>
          </section>
        </ViewportModal>
      )}

      {refundMethodTarget && (
        <ViewportModal open onClose={() => setRefundMethodTarget(null)} labelledBy="refund-method-title" busy={isActionLoading} panelClassName="max-w-lg" testId="refund-method-modal">
          <section className="flex min-h-0 flex-1 flex-col">
            <header className="border-b border-[#0F2A43]/10 px-6 py-5">
              <p className="text-xs font-bold text-emerald-700">{localize("Xác nhận hoàn tiền", "Confirm refund")}</p>
              <h2 id="refund-method-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{localize("Tạo quy trình hoàn tiền", "Create refund workflow")}</h2>
              <p className="mt-1 text-sm text-[#66727C]">{localize("Đơn", "Reservation")} {refundMethodTarget.reservation.reservationCode} · <span className="font-bold tabular-nums text-[#0F2A43]">{formatVND(refundMethodTarget.context === "CHECKOUT" ? refundMethodTarget.quote?.expectedRefundAmount || 0 : refundMethodTarget.reservation.paidAmount || 0)}</span></p>
            </header>
            <div className="lux-scrollbar min-h-0 flex-1 overflow-y-auto px-6 py-5">
              {refundMethodTarget.context === "CANCELLATION" ? (
                <div className="space-y-4">
                  <section className="rounded-xl border border-[#0F2A43]/10 bg-[#FBFAF6] p-4">
                    <div className="grid gap-3 sm:grid-cols-3">
                      <div><p className="text-xs font-bold uppercase text-[#66727C]">Đã thu</p><p className="mt-1 font-bold tabular-nums text-[#0F2A43]">{formatVND(refundMethodTarget.reservation.paidAmount || 0)}</p></div>
                      <label className="text-xs font-bold uppercase text-[#66727C]">Tiền phạt
                        <input data-modal-autofocus type="number" min={0} max={refundMethodTarget.reservation.paidAmount || 0} step={1000} value={cancellationPenaltyAmount} onChange={(event) => { const value = event.target.value.replace(/\D/g, ""); setCancellationPenaltyAmount(value); setCancellationPenaltyReasonCode(Number(value || 0) > 0 ? (cancellationPenaltyReasonCode === "NO_PENALTY" ? "LATE_CANCELLATION" : cancellationPenaltyReasonCode) : "NO_PENALTY"); setCancellationPenaltyError(""); }} className="mt-1 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm font-bold tabular-nums text-[#0F2A43] outline-none focus:border-[#B8944F]" />
                      </label>
                      <div><p className="text-xs font-bold uppercase text-[#66727C]">Sẽ hoàn</p><p className="mt-1 font-bold tabular-nums text-emerald-800">{formatVND(Math.max(0, (refundMethodTarget.reservation.paidAmount || 0) - (Number(cancellationPenaltyAmount) || 0)))}</p></div>
                    </div>
                    {Number(cancellationPenaltyAmount || 0) > 0 && <div className="mt-4 grid gap-3"><label className="text-sm font-semibold text-[#0F2A43]">Loại chính sách phạt *<select value={cancellationPenaltyReasonCode} onChange={(event) => { setCancellationPenaltyReasonCode(event.target.value); setCancellationPenaltyError(""); }} className="mt-2 min-h-11 w-full rounded-lg border border-[#0F2A43]/15 bg-white px-3 text-sm"><option value="LATE_CANCELLATION">Hủy sát ngày nhận phòng</option><option value="NO_SHOW_POLICY">Chính sách không đến</option><option value="MANUAL_POLICY_EXCEPTION">Ngoại lệ chính sách được phê duyệt</option></select></label><label className="text-sm font-semibold text-[#0F2A43]">Căn cứ áp dụng *<textarea rows={2} maxLength={500} value={cancellationPenaltyNote} onChange={(event) => { setCancellationPenaltyNote(event.target.value); setCancellationPenaltyError(""); }} className="mt-2 w-full resize-none rounded-lg border border-[#0F2A43]/15 bg-white px-3 py-2 text-sm" /></label></div>}
                  </section>
                  <div className="rounded-xl border border-sky-300 bg-sky-50 p-4 text-sm leading-6 text-sky-950">
                    <p className="font-bold">QR</p>
                    <p className="mt-1">{localize("Khách có thể bổ sung tài khoản sau khi duyệt hủy. Số tiền hoàn do backend lấy từ ledger rồi trừ tiền phạt; staff không được nhập số tiền hoàn trực tiếp.", "The guest can submit their bank details after cancellation approval. The backend derives the refund from the ledger minus the penalty; staff cannot enter a refund amount directly.")}</p>
                  </div>
                  {cancellationPenaltyError && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm font-semibold text-rose-700">{cancellationPenaltyError}</p>}
                </div>
              ) : (
                <>
                  <RefundChannelSelector value={refundChannel} onChange={value=>{ confirmChannel(null); setRefundChannel(value); }} localize={localize} />
                {channelChange && <label className="flex items-center gap-2 py-3 text-sm font-semibold">
                  <input type="checkbox" checked={consentFor===channelChange}
                    onChange={e=>confirmChannel(e.target.checked ? channelChange : null)}/>
                  {localize("Khách đồng ý đổi phương thức cho khoản lập lại và đã xác minh chưa chi.", "Guest agreed to the new method for this unpaid refund.")}
                </label>}
                </>
              )}
            </div>
            <footer className="flex flex-col-reverse gap-3 border-t border-[#0F2A43]/10 px-6 py-4 sm:flex-row sm:justify-end">
              <button type="button" disabled={isActionLoading} onClick={() => setRefundMethodTarget(null)} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] hover:bg-[#F1F0EA] disabled:opacity-50">{localize("Quay lại", "Back")}</button>
              <button type="button" disabled={isActionLoading || (!!channelChange && consentFor!==channelChange)} onClick={() => void confirmRefundMethod()} className="min-h-11 rounded-lg bg-emerald-700 px-5 text-sm font-bold text-white hover:bg-emerald-800 disabled:opacity-50">{isActionLoading ? localize("Đang xử lý...", "Processing...") : localize("Xác nhận tạo hoàn tiền", "Confirm refund workflow")}</button>
            </footer>
          </section>
        </ViewportModal>
      )}

      {manualRefundTarget && (
        <ViewportModal open onClose={closeManualRefundDetails} labelledBy="manual-refund-title" busy={isActionLoading} panelClassName="max-w-2xl" zIndexClassName="z-[90]" testId="manual-refund-modal">
          <form onSubmit={completeManualRefund} className="flex min-h-0 flex-1 flex-col" noValidate>
            <header className="border-b border-[#0F2A43]/10 px-6 py-5">
              <p className="text-xs font-bold uppercase tracking-[0.14em] text-sky-700">{localize("Hoàn tiền QR", "QR refund")}</p>
              <h2 id="manual-refund-title" className="mt-1 text-xl font-bold text-[#0F2A43]">{completedRefund
                ? manualRefundDetails.completionMethod === "MANUAL_FALLBACK" ? localize("Hồ sơ hoàn tiền dự phòng", "Manual refund record") : localize("Hồ sơ hoàn tiền ngân hàng", "Bank refund record")
                : awaitingReceipt ? localize("Ngân hàng đã xác nhận tiền ra", "Bank debit confirmed") : fallbackOpen ? localize("Xác nhận hoàn tiền dự phòng", "Manual refund confirmation") : localize("Đối chiếu khoản hoàn ngân hàng", "Bank refund reconciliation")}</h2>
              <p className="mt-1 text-sm text-[#66727C]">{refundReference(manualRefundTarget)} · <span className="font-bold tabular-nums text-[#0F2A43]">{formatVND(manualRefundTarget.amount)}</span></p>
            </header>

            <div className="lux-scrollbar min-h-0 flex-1 space-y-5 overflow-y-auto px-6 py-5">
              {isManualDetailsLoading ? (
                <div role="status" aria-live="polite" className="rounded-xl bg-[#F1F0EA] p-5 text-sm font-semibold text-[#66727C]">{localize("Đang tải dữ liệu được bảo vệ...", "Loading protected details...")}</div>
              ) : manualRefundDetails ? (
                <>
                  <section className="rounded-xl border border-[#0F2A43]/10 bg-[#FBFAF6] p-4" aria-labelledby="manual-recipient-title">
                    <h3 id="manual-recipient-title" className="text-sm font-bold text-[#0F2A43]">{localize("Tài khoản khách nhận tiền", "Customer recipient account")}</h3>
                    {manualRefundDetails.earlierTransferOnly && <p role="status" className="my-2 text-sm font-bold text-amber-950">
                      {localize("Chỉ đối soát lệnh cũ theo biên lai ghi đúng giờ chuyển. Không chuyển thêm tiền.",
                        "Reconcile the earlier transfer using its receipt and time. Do not transfer again.")}
                    </p>}
                    {recipientCheck && !manualRefundDetails.waitingForRecipientCorrection &&
                      <CancellationRecipient key={operatorScope+"-"+manualRefundDetails.refundId+"-"+manualRefundDetails.refundVersion}
                        item={manualRefundDetails} check={recipientCheck} manager={isAdmin} bank
                        change={data=>setRecipientDraft({operator:operatorScope,data})}
                        reviewed={!!reviewedPayment} readOnly={reviewHold || !!reviewState?.reopenAllowed || manualRefundDetails.payoutReconciliationRequired || completedRefund || isActionLoading}
                        refresh={async()=>{await openManualRefundDetails(manualRefundTarget); await loadPendingRefunds();}}/>}
                    {!recipientCheck && !manualRefundDetails.waitingForRecipientCorrection && !completedRefund &&
                      <VerifyRecipient key={manualRefundDetails.refundId + "-" + manualRefundDetails.refundVersion}
                        item={manualRefundDetails} manager={isAdmin} bank refresh={async()=>{
                          await openManualRefundDetails(manualRefundTarget); await loadPendingRefunds();
                        }}/>}
                    {manualRefundDetails.waitingForRecipientCorrection && manualRefundDetails.reservationId &&
                      <CorrectionEmailStatus key={manualRefundDetails.refundId + ":" + (manualRefundDetails.correctionEmail?.noticeId ?? "pending")}
                        bookingId={manualRefundDetails.reservationId} email={manualRefundDetails.correctionEmail}/>}
                    {awaitingBank && manualRefundDetails.payoutStartedAt && !manualRefundDetails.payoutReconciliationRequired && !fallbackOpen &&
                      <p role="status" className="mt-2 text-sm">{localize("Đã bắt đầu chuyển khoản lúc", "Transfer started at")} {refundTime(manualRefundDetails.payoutStartedAt, localeTag)} ({localize("giờ Việt Nam", "Vietnam time")}).
                        {" "}{localize("Đang chờ ngân hàng xác nhận. Tài khoản nhận tiền đang khóa.", "Waiting for bank confirmation. The receiving account is locked.")}</p>}
                    {!reviewHold && reportableBookingId && (
                      <ReportWrongAccount key={manualRefundDetails.refundId + ":" + manualRefundDetails.refundVersion} bookingId={reportableBookingId} disabled={isActionLoading}
                        refundId={manualRefundDetails.refundId} version={manualRefundDetails.refundVersion} needsEvidence={Boolean(manualRefundDetails.payoutReconciliationRequired || manualRefundDetails.payoutHandledByAnotherOperator)}
                        onUnknown={manualRefundDetails.refundQrCodeUrl ? () => returnRefundToQr("SENT_OR_UNKNOWN") : undefined}
                        onRequested={result => {
                          setManualRefundDetails(previous => previous && previous.refundId === manualRefundDetails.refundId && previous.refundVersion <= result.refundVersion
                            ? { ...previous, refundVersion: result.refundVersion, waitingForRecipientCorrection: true, correctionEmail: result.correctionEmail, canRequestRecipientCorrection: false, payoutStartedAt: undefined, payoutStartRequired: false, refundQrCodeUrl: undefined, payoutReconciliationRequired: false } : previous);
                          showToast(result.mailNeedsAttention ? localize("QR đã khóa. Hãy kiểm tra trạng thái email bên dưới.", "QR locked. Check the email status below.") : localize("Đã yêu cầu gửi email cho khách sửa tài khoản.", "Correction email queued."));
                          void Promise.all([loadPendingRefunds(), loadReservations()]);
                        }}/>)}
                    <dl className="mt-3 grid gap-3 text-sm sm:grid-cols-2">
                      <div><dt className="text-xs font-semibold text-[#66727C]">{localize("Ngân hàng", "Bank")}</dt><dd className="mt-1 font-bold text-[#0F2A43]">{manualRefundDetails.bankName}</dd></div>
                      <div><dt className="text-xs font-semibold text-[#66727C]">{localize("Chủ tài khoản", "Account holder")}</dt><dd className="mt-1 font-bold uppercase text-[#0F2A43]">{manualRefundDetails.accountHolderName}</dd></div>
                      <div className="sm:col-span-2"><dt className="text-xs font-semibold text-[#66727C]">{localize("Số tài khoản", "Account number")}</dt><dd className="mt-1 break-all font-mono text-base font-bold tracking-wide text-[#0F2A43]">{reviewState && (reviewHold || !awaitingBank) ? "•••• "+manualRefundDetails.accountNumber.slice(-4) : manualRefundDetails.accountNumber}</dd></div>
                    </dl>
                    <div className="mt-4 grid gap-3 rounded-xl border border-[#B8944F]/30 bg-[#F7F1E4] p-4 sm:grid-cols-2">
                      <div><p className="text-[11px] font-bold uppercase tracking-wider text-[#80632F]">{localize("Số tiền hoàn", "Refund amount")}</p><p className="mt-1 text-xl font-bold tabular-nums text-[#0F2A43]">{formatVND(manualRefundDetails.expectedAmount || manualRefundDetails.amount)}</p></div>
                      <div><p className="text-[11px] font-bold uppercase tracking-wider text-[#80632F]">{localize("Mã hoàn tiền", "Refund code")}</p><p className="mt-1 break-all font-mono text-base font-black tracking-wide text-[#0F2A43]">{manualRefundDetails.refundCode}</p></div>
                    </div>
                    {reviewState && <DebitReview key={operatorScope+"-"+reviewState.snapshot} review={reviewState}
                      ticket={manualRefundDetails} admin={!!isAdmin} receipt={currentReceiptUrl}
                      refresh={async error=>{
                        const latest = await openManualRefundDetails(manualRefundTarget);
                        if (latest && error) setManualTransferError(error);
                        await Promise.all([loadPendingRefunds(),loadSePayReviewEvents(),loadReservations()]);
                      }}/>}
                    {!reviewHold && awaitingBank && manualRefundDetails.payoutReconciliationRequired && <p role="status" className="mt-3 rounded-lg bg-amber-50 p-3 text-amber-950">
                      {manualRefundDetails.bankDebitReported
                        ? localize("Ngân hàng đã báo có tiền ra. Hãy kiểm tra số tiền và tài khoản đã nhận. Mã QR tạm khóa.", "The bank reported a debit. Check the amount and the receiving account. The QR is locked.")
                        : localize("Chưa rõ tiền đã chuyển hay chưa. Mã QR tạm khóa. Hãy kiểm tra giao dịch với ngân hàng.", "The transfer outcome is unknown. The QR is locked. Check the transfer with the bank.")}
                    </p>}
                    {awaitingBank && !fallbackOpen && manualRefundDetails.mayReportUnknown
                      && (!reportableBookingId || !manualRefundDetails.refundQrCodeUrl) && <button type="button" disabled={isActionLoading}
                      className="mt-3 min-h-11 rounded-lg border border-amber-700 px-3 font-bold" onClick={() => void returnRefundToQr("SENT_OR_UNKNOWN")}>
                      {localize("Đã gửi lệnh hoặc chưa chắc", "Transfer submitted or unsure")}
                    </button>}
                    {isAdmin && awaitingBank && !fallbackOpen && !manualRefundDetails.reservationId && manualRefundDetails.payoutReconciliationRequired && (
                      <div className="mt-3 space-y-2">
                        <label className="block font-semibold">{localize("Căn cứ ngân hàng xác nhận chưa chi tiền", "Bank evidence that no payment was made")}
                          <textarea className="mt-1 block w-full rounded-lg border p-2" maxLength={500} value={manualFallbackReason}
                            onChange={event => setManualFallbackReason(event.target.value)}/>
                        </label>
                        <button type="button" disabled={!manualFallbackReason.trim() || isActionLoading} className="min-h-11 rounded-lg border px-3 font-bold"
                          onClick={() => void returnRefundToQr("VERIFIED_UNPAID", manualFallbackReason.trim())}>
                          {localize("Xác nhận đã đối soát và chưa chi", "Verify no debit after reconciliation")}
                        </button>
                      </div>
                    )}
                    {!reviewHold && awaitingBank && !fallbackOpen && manualRefundDetails.proofAssetId && (
                      <p className="mt-4 rounded-lg bg-amber-50 p-3 text-sm font-semibold text-amber-950">{localize("Biên lai đã chọn vẫn được giữ trong hồ sơ dự phòng. Nếu ngân hàng đã trừ tiền, hãy chờ đối soát.", "The draft receipt is saved. If the bank has already debited the account, wait for reconciliation.")}</p>
                    )}
                    {!reviewHold && awaitingBank && manualRefundDetails.otherScreen && <p role="status" className="mt-3 text-sm text-amber-950">
                      {localize("Bạn đã mở lệnh ở màn hình khác. Không chuyển lại. Nếu chưa rõ, báo để đối soát.", "You opened this transfer on another screen. Do not send again. Report an uncertain result.")}
                    </p>}
                    {!reviewHold && awaitingBank && manualRefundDetails.payoutHandledByAnotherOperator && <p role="status" className="mt-3 rounded-lg bg-amber-50 p-3 text-sm text-amber-950">
                      {localize("Một nhân viên khác đã bắt đầu chuyển khoản. Hãy đối chiếu giao dịch với người đang xử lý.", "Another team member has started this transfer. Check its status with them.")}
                    </p>}
                    {!reviewHold && (manualRefundDetails.payoutStartRequired || (recipientCheck && awaitingBank && isAdmin &&
                      manualRefundDetails.verificationRequired && !manualRefundDetails.payoutReconciliationRequired &&
                      !manualRefundDetails.waitingForRecipientCorrection)) && !fallbackOpen &&
                      <button type="button" disabled={isActionLoading || !!(recipientCheck && !recipientCheck.ready)} className="mt-3 min-h-11 rounded-lg bg-[#0F2A43] px-4 text-sm font-bold text-white disabled:opacity-50"
                      onClick={async () => {
                        if (qrOpening.current) return;
                        qrOpening.current = true;
                        setIsActionLoading(true); setManualTransferError("");
                        try {
                          const response = await apiClient.post<ManualRefundDetails>("/api/reservation-operations/refunds/" + manualRefundDetails.refundId + "/begin", {
                            version: manualRefundDetails.refundVersion, screen: qrPage(), verification: recipientCheck?.verification,
                          });
                          setRecipientDraft(null);
                          interruptQr(document.hidden || !navigator.onLine);
                          setManualRefundDetails(response.data);
                        } catch (error) { await openManualRefundDetails(manualRefundTarget); setManualTransferError(getApiErrorMessage(error, "Không thể mở QR chuyển khoản.")); }
                        finally { qrOpening.current = false; setIsActionLoading(false); }
                      }}>Bắt đầu chuyển khoản bằng QR</button>}
                    {awaitingBank && qrInterrupted && manualRefundDetails.refundQrCodeUrl && <p role="alert">
                      {localize("Đã ẩn QR. Kiểm tra giao dịch trước khi tiếp tục, không chuyển lại.", "QR hidden. Check the result and do not transfer again.")}
                      <button type="button" className="min-h-11 px-2 font-bold underline" onClick={()=>void openManualRefundDetails(manualRefundTarget)}>
                        {localize("Kiểm tra trạng thái","Check status")}
                      </button>
                    </p>}
                    {awaitingBank && !manualRefundDetails.fallbackOpened && !qrInterrupted && manualRefundDetails.refundQrCodeUrl && !manualQrFailed && (
                      <div className="mt-4 flex flex-col items-center rounded-xl border border-sky-200 bg-white p-4 text-center">
                        {/* Provider-owned dynamic QR URLs are intentionally rendered without next/image host optimization. */}
                        <img
                          src={manualRefundDetails.refundQrCodeUrl}
                          alt={localize("QR chuyển khoản hoàn tiền", "Refund bank-transfer QR")}
                          width={220}
                          height={220}
                          loading="eager"
                          decoding="async"
                          onError={() => setManualQrFailed(true)}
                          className="h-[220px] w-[220px] object-contain"
                        />
                        {!manualRefundDetails.proofAssetId && <p className="mt-2 text-xs font-medium leading-5 text-sky-900">{localize("Quét QR bằng ứng dụng ngân hàng, giữ nguyên số tiền và nội dung để hệ thống tự đối chiếu.", "Scan with a banking app and keep the exact amount and memo so the system can reconcile automatically.")}</p>}
                        {manualRefundDetails.transferContent && (
                          <p className="mt-2 rounded-lg bg-sky-50 px-3 py-2 font-mono text-xs font-bold text-sky-950">{localize("Nội dung", "Transfer content")}: {manualRefundDetails.transferContent}</p>
                        )}
                      </div>
                    )}
                    {awaitingBank && !manualRefundDetails.fallbackOpened && !qrInterrupted && manualRefundDetails.refundQrCodeUrl && manualQrFailed && (
                      <div className="mt-4 rounded-xl border border-amber-200 bg-amber-50 p-4 text-sm text-amber-950" role="alert">
                        <p className="font-bold">{localize("Không tải được ảnh QR trong trang.", "The QR image could not be loaded inline.")}</p>
                        <button type="button" onClick={()=>void openManualRefundDetails(manualRefundTarget)} className="mt-2 inline-flex min-h-11 items-center font-bold underline underline-offset-4">{localize("Kiểm tra lại trên phiếu", "Recheck on this form")}</button>
                      </div>
                    )}
                  </section>

                  {awaitingBank && !manualRefundDetails.verificationRequired && !manualRefundDetails.waitingForRecipientCorrection && !manualRefundDetails.payoutReconciliationRequired && !manualRefundDetails.payoutStartRequired && (
                    <section className="rounded-xl border border-sky-200 bg-sky-50 p-4 text-sm text-sky-950" aria-live="polite">
                      <h3 className="font-bold">{localize("Chờ hệ thống đối chiếu giao dịch tiền ra", "Awaiting a matching bank debit")}</h3>
                      <p className="mt-1">{localize("Khi SePay ghi nhận đúng mã hoàn và số tiền, hệ thống tự hoàn tất khoản hoàn.", "A bank debit matching the refund code and amount completes the refund automatically.")}</p>
                      {payoutConfig?.configured && <p className="mt-3 text-xs">{localize("Tài khoản chi hoàn", "Payout account")} · {[payoutConfig.bankName || payoutConfig.bankCode, payoutConfig.accountNumberMasked].filter(Boolean).join(" · ")}</p>}
                    </section>
                  )}
                  {awaitingReceipt && (
                    <section role="status" className="rounded-xl border border-emerald-200 bg-emerald-50 p-4 text-sm text-emerald-950">
                      <h3 className="font-bold">{localize("Đã khớp mã hoàn và số tiền", "Refund code and amount matched")}</h3>
                      {manualRefundDetails.bankConfirmedAtUtc && <p className="mt-1">{localize("Thời điểm ngân hàng ghi nhận", "Bank posting time")} · {new Date(manualRefundDetails.bankConfirmedAtUtc).toLocaleString(localeTag, { timeZone: "Asia/Ho_Chi_Minh" })} (GMT+7)</p>}
                      {manualRefundDetails.bankReferenceCode && <p className="mt-1">{localize("Mã tham chiếu ngân hàng", "Bank reference")} · {manualRefundDetails.bankReferenceCode}</p>}
                    </section>
                  )}
                  {!reviewHold && isAdmin && awaitingBank && !fallbackOpen && !manualRefundDetails.waitingForRecipientCorrection &&
                    (!recipientCheck || (!!manualRefundDetails.payoutStartedAt &&
                      (!manualRefundDetails.payoutReconciliationRequired || manualRefundDetails.earlierTransferOnly))) &&
                    !manualRefundDetails.recipientCorrectionUnderReview && (
                    <details className="rounded-xl border border-amber-200 px-4 py-3 text-sm text-amber-950">
                      <summary className="cursor-pointer font-semibold">{localize("Xử lý sự cố đối chiếu (quản trị viên)", "Reconciliation issue (administrator)")}</summary>
                      <p className="mt-2">{localize("Chỉ mở khi đã kiểm tra chứng từ chuyển thành công nhưng hệ thống chưa đối chiếu được giao dịch.", "Open only after checking a successful bank receipt when automatic reconciliation is unavailable.")}</p>
                      <label className="mt-3 block font-semibold">{localize("Lý do mở xác nhận dự phòng", "Reason for manual confirmation")}
                        <input value={manualFallbackReason} maxLength={255} onChange={event => setManualFallbackReason(event.target.value)} className="mt-1 block min-h-11 w-full rounded-lg border border-amber-300 bg-white px-3" />
                      </label>
                      <button type="button" onClick={() => void openAdminRefundFallback()} disabled={isActionLoading || !manualFallbackReason.trim()} className="mt-3 min-h-11 rounded-lg border border-amber-700 px-4 font-bold disabled:opacity-50">{localize("Mở xác nhận dự phòng", "Open manual confirmation")}</button>
                    </details>
                  )}
                  {(awaitingReceipt || fallbackOpen || completedRefund) && (
                    <section className="space-y-4 rounded-xl border border-[#0F2A43]/15 bg-white p-4" aria-labelledby="refund-receipt-title">
                      <h3 id="refund-receipt-title" className="text-sm font-bold text-[#0F2A43]">{localize("Biên lai chuyển khoản", "Transfer receipt")}</h3>
                      {recipientCheck && fallbackOpen && manualRefundDetails.earlierTransferOnly && <p role="status">
                        {localize("Không chuyển thêm. Chỉ ghi nhận giao dịch đã thực hiện khi căn cứ còn hiệu lực, theo thời điểm trên biên lai.",
                          "Do not transfer again. Only record an earlier transfer made while authorization was valid.")}
                      </p>}
                      {!reviewHold && waitingForLateDebit && <p role="status" className="text-sm text-[#66727C]">{localize("Đã xác nhận hoàn tiền thủ công. Hệ thống đang chờ đối chiếu giao dịch tiền ra qua SePay.", "Refund confirmed manually. Waiting for the matching SePay bank debit.")}</p>}
                      {fallbackOpen && <p className="text-sm text-amber-900">{localize("Lý do xử lý dự phòng", "Reason for manual processing")} · {manualRefundDetails.fallbackReason}</p>}
                      {completedRefund && <dl className="grid gap-3 text-sm sm:grid-cols-2">
                        {[
                          [localize("Xác nhận hoàn lúc", "Confirmed at"), formatDate(manualRefundDetails.completedAt)],
                          [localize("Người xác nhận", "Confirmed by"), reviewedPayment && manualRefundDetails.completionMethod==="SEPAY_WEBHOOK" ? "#"+reviewedPayment.reviewer : manualRefundDetails.confirmedBy || (manualRefundDetails.completionMethod === "SEPAY_WEBHOOK" ? "SePay" : undefined)],
                          [localize("Thời điểm chuyển", "Transfer time"), manualRefundDetails.transferredAt && formatDate(manualRefundDetails.transferredAt)],
                          [localize("Người mở dự phòng", "Opened by"), manualRefundDetails.fallbackOpenedBy],
                          [localize("Mở dự phòng lúc", "Manual review opened at"), manualRefundDetails.fallbackOpenedAtUtc && formatDate(manualRefundDetails.fallbackOpenedAtUtc)],
                          [localize("Lý do xử lý dự phòng", "Reason for manual processing"), manualRefundDetails.fallbackReason],
                          [localize("Đối chiếu ngân hàng lúc", "Bank debit matched at"), manualRefundDetails.bankConfirmedAtUtc && formatDate(manualRefundDetails.bankConfirmedAtUtc)],
                          [localize("Mã tham chiếu ngân hàng", "Bank reference"), manualRefundDetails.bankReferenceCode],
                        ].filter(([, value]) => Boolean(value)).map(([label, value]) => <div key={label}><dt className="text-xs text-[#66727C]">{label}</dt><dd className="break-words font-semibold">{value}</dd></div>)}
                      </dl>}
                      {!completedRefund && <label className="block text-sm font-semibold text-[#0F2A43]">
                        {localize("Thời điểm chuyển trên biên lai (giờ Việt Nam) *", "Transfer time on receipt (Vietnam time) *")}
                        <input type="datetime-local" step="1" required value={manualTransferredAt}
                          max={new Date().toLocaleString("sv-SE", { timeZone: "Asia/Ho_Chi_Minh" }).replace(" ", "T")}
                          onChange={event => { setManualTransferredAt(event.target.value); setManualTransferError(""); }}
                          className="mt-1 block min-h-11 w-full rounded-lg border border-[#0F2A43]/20 bg-white px-3" />
                      </label>}
                      {!reviewHold && completedRefund && isAdmin && <label className="block text-sm font-semibold text-[#0F2A43]">
                        {localize("Lý do cập nhật biên lai", "Reason for receipt change")}
                        <textarea value={receiptChangeReason} onChange={event => setReceiptChangeReason(event.target.value)} maxLength={500}
                          disabled={isManualProofUploading} rows={2} className="mt-1 block w-full rounded-lg border border-[#0F2A43]/20 px-3 py-2" />
                        <span className="mt-1 block text-xs font-normal text-[#66727C]">{localize("Nhập lý do trước khi chọn ảnh. Thay đổi sẽ được ghi vào lịch sử hoạt động của đơn.", "Enter a reason before selecting an image. The change will appear in the reservation activity history.")}</span>
                      </label>}
                      {completedRefund && currentReceiptUrl && <a href={currentReceiptUrl} target="_blank" rel="noreferrer" className="inline-block text-sm font-bold underline">{localize("Xem biên lai hiện tại", "View current receipt")}</a>}
                      {!reviewHold && (!completedRefund || isAdmin) && (
                      <ImageUploadField id="manual-refund-proof" folder="REFUND_PROOFS" refundId={manualRefundTarget.refundId}
                        value={manualTransferProof?.url || ""} label={localize("Ảnh biên lai *", "Receipt image *")} alt={localize("Biên lai hoàn tiền", "Refund receipt")}
                        description={localize("Ảnh JPEG, PNG hoặc WebP, tối đa 5 MB.", "JPEG, PNG or WebP, up to 5 MB.")}
                        changeReason={completedRefund ? receiptChangeReason : undefined} previousProofAssetId={manualRefundDetails.proofAssetId}
                        disabled={receiptConflict || isActionLoading || (!isAdmin && Boolean(manualRefundDetails.proofAssetId)) || (completedRefund && !receiptChangeReason.trim())}
                        onUploaded={receiptUploaded} onUploadingChange={setIsManualProofUploading} />)}
                      {fallbackOpen && isAdmin && <label className="block text-sm font-semibold">{localize("Trạng thái lệnh chuyển khi quay lại QR", "Transfer status when returning to QR")}
                        <select className="mt-1 block min-h-11 w-full rounded-lg border px-2" value={transferState}
                          onChange={event => setTransferState(event.target.value as typeof transferState)}>
                          <option value="">{localize("Chọn trạng thái lệnh chuyển", "Select transfer status")}</option>
                          {!manualRefundDetails.payoutReconciliationRequired && <option value="NOT_SENT">{localize("Chưa gửi lệnh chuyển", "Transfer not submitted")}</option>}
                          <option value="SENT_OR_UNKNOWN">{localize("Đã gửi lệnh hoặc chưa chắc", "Transfer submitted or unsure")}</option>
                        </select>
                      </label>}
                      {fallbackOpen && (
                        <label className="flex items-start gap-2 text-sm text-amber-950">
                          <input type="checkbox" checked={manualTransferConfirmed} disabled={!manualTransferProof?.assetId}
                            onChange={event => setConfirmedProofId(event.target.checked ? manualTransferProof?.assetId ?? null : null)} className="mt-1" />
                          {localize("Tôi đã đối chiếu chứng từ ngân hàng với người nhận, số tiền và mã hoàn.", "I checked the bank receipt against the recipient, amount and refund code.")}
                        </label>
                      )}
                    </section>
                  )}
                </>
              ) : null}

              {manualTransferError && <p role="alert" className="rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm font-medium text-rose-700">{manualTransferError}</p>}
            </div>

            <footer className="flex flex-col-reverse gap-3 border-t border-[#0F2A43]/10 px-6 py-4 sm:flex-row sm:justify-end">
              {isAdmin && fallbackOpen && (
                <button type="button" disabled={isActionLoading || isManualProofUploading || !transferState} onClick={() => transferState && void returnRefundToQr(transferState)}
                  className="min-h-11 rounded-lg border border-sky-800 px-4 font-bold text-sky-950 disabled:opacity-50">
                  {localize("Quay lại QR", "Return to QR")}
                </button>
              )}
              <button type="button" disabled={isActionLoading} onClick={closeManualRefundDetails} className="min-h-11 rounded-lg border border-[#0F2A43]/20 px-5 text-sm font-bold text-[#0F2A43] hover:bg-[#F1F0EA] disabled:opacity-50">{localize("Đóng", "Close")}</button>
              {(awaitingReceipt || fallbackOpen) && (
                <button type="submit" disabled={isActionLoading || isManualDetailsLoading || isManualProofUploading || !canFinishRefund}
                  className="min-h-11 rounded-lg bg-[#0F2A43] px-5 text-sm font-bold text-white hover:bg-[#091E30] disabled:cursor-not-allowed disabled:opacity-50">
                  {isManualProofUploading ? localize("Đang tải ảnh…", "Uploading…") : fallbackOpen ? localize("Xác nhận thủ công", "Confirm manually") : localize("Xác nhận hoàn tất", "Complete refund")}
                </button>
              )}
            </footer>
          </form>
        </ViewportModal>
      )}

      <ViewportModal
        open={Boolean(serviceReservationTarget)}
        onClose={() => setServiceReservationTarget(null)}
        labelledBy="reservation-services-title"
        panelClassName="max-w-5xl"
        testId="reservation-services-modal"
      >
        {serviceReservationTarget && (
          <section className="lux-scrollbar min-h-0 flex-1 overflow-y-auto bg-[#FBFAF6] p-5 sm:p-6">
            <div className="mb-5 flex items-start justify-between gap-4 border-b border-[#0F2A43]/10 pb-4">
              <div>
                <p className="text-[10px] font-bold uppercase tracking-[0.18em] text-[#80632F]">
                  {localize("Vận hành lưu trú", "Stay operations")}
                </p>
                <h2 id="reservation-services-title" className="mt-1 font-serif text-2xl font-bold text-[#0F2A43]">
                  {localize("Dịch vụ thêm", "Add-on services")} · {serviceReservationTarget.reservationCode}
                </h2>
              </div>
              <button
                type="button"
                onClick={() => setServiceReservationTarget(null)}
                aria-label={localize("Đóng", "Close")}
                className="flex h-11 w-11 shrink-0 items-center justify-center rounded-full border border-[#0F2A43]/15 bg-white text-xl text-[#0F2A43] transition hover:border-[#B8944F] hover:bg-[#F0EADF]"
              >
                ×
              </button>
            </div>
            <ReservationServicesPanel
              reservationId={serviceReservationTarget.id}
              reservationCode={serviceReservationTarget.reservationCode}
              reservationStatus={serviceReservationTarget.status}
              guestCount={serviceReservationTarget.inHouseGuestCount ?? serviceReservationTarget.guestCount}
              checkIn={serviceReservationTarget.checkIn}
              checkOut={serviceReservationTarget.checkOut}
              actualCheckIn={serviceReservationTarget.actualCheckIn}
              initialServices={serviceReservationTarget.services || []}
              operator
              onChanged={() => loadReservations()}
            />
          </section>
        )}
      </ViewportModal>

      {toast && <Toast message={toast.message} type={toast.type} onClose={() => setToast(null)} />}
      {invoicePreview && (
        <ReservationInvoiceModal
          invoice={invoicePreview.invoice}
          returnFocusTo={invoicePreview.trigger}
          onClose={() => setInvoicePreview(null)}
        />
      )}
      {departureTarget && <RoomDepartureModal key={departureTarget.id} id={departureTarget.id} code={departureTarget.reservationCode}
        onEditFee={() => void openFinalPayment(departureTarget, true)} feeEditorOpen={isRefundFeeOpen}
        onClose={() => setDepartureTarget(null)} onSaved={() => void loadReservations()} />}
    </div>
  );
}
