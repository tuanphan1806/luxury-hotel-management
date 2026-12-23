"use client";

import Image from "next/image";
import RefundRecipientForm, { recipientAvailable } from "./RefundRecipientForm";
import { useReceiptUrl } from "@/lib/use-receipt-url";
import { useId } from "react";
import { useLanguage } from "@/components/i18n/LanguageProvider";

export type CustomerRefund = {
  cancellationReceiptAvailable?: boolean;
  refundId?: string;
  refundCode?: string;
  refundVersion?: number;
  recipientContactPaused?: boolean;
  canRequestRecipientCorrection?: boolean;
  waitingForRecipientCorrection?: boolean;
  payoutReconciliationRequired?: boolean;
  bankSummary?: string;
  recipientLocked?: boolean;
  needsPayoutReview?: boolean;
  verifiedUnpaid?: boolean;
  channel: "MANUAL_BANK_TRANSFER" | "CASH_AT_COUNTER";
  status: "AWAITING_CUSTOMER_INFO" | "READY_FOR_MANUAL_TRANSFER" | "REQUESTED" | "PROCESSING" | "SUCCEEDED" | "FAILED" | "MANUAL_REVIEW" | "CANCELLED";
  awaitingStaffConfirmation?: boolean;
  amount: number;
  disbursedAmount?: number;
  requestedAt?: string;
  completedAt?: string;
  transferredAt?: string;
  proofImageUrl?: string;
  proofContentType?: string;
  completionMethod?: "SEPAY_WEBHOOK" | "MANUAL_FALLBACK" | "CASH_HANDOVER" | "LEGACY";
};

export function needsAccount(row: CustomerRefund) {
  return recipientAvailable(row) && (row.waitingForRecipientCorrection || !row.bankSummary);
}

// Focus a single outstanding source, or the group when the customer must choose.
export function focusRefundDetails(container: HTMLElement | null) {
  const actions = container?.querySelectorAll<HTMLElement>("[data-needs-account]");
  const target = actions?.length === 1 ? actions[0]
    : container?.querySelector<HTMLElement>("[data-refund-progress]") ?? container;
  target?.focus({ preventScroll: true });
  target?.scrollIntoView({ block: "start" });
}

interface RefundProgressCardProps {
  reservationId: number;
  onSaved: React.ComponentProps<typeof RefundRecipientForm>["onSaved"];
  refunds?: CustomerRefund[];
  guestToken?: string | null;
}

const formatVND = (value?: number) => `${Number(value || 0).toLocaleString("vi-VN")} đ`;

export default function RefundProgressCard({ refunds = [], guestToken, reservationId, onSaved }: RefundProgressCardProps) {
  const { localeTag, localize } = useLanguage();
  const titleId = useId();
  if (refunds.length === 0) return null;

  const statusMeta = (refund: CustomerRefund) => {
    const { status } = refund;
    if (refund.awaitingStaffConfirmation) return {
      label: localize("Ngân hàng đã xác nhận tiền ra", "Bank debit confirmed"),
      tone: "border-sky-200 bg-sky-50 text-sky-800",
    };
    if (status === "CANCELLED") return { label: localize("Đã hủy yêu cầu hoàn", "Refund cancelled"), tone: "border-slate-200 bg-slate-50 text-slate-700" };
    if (status === "SUCCEEDED") return {
      label: localize("Đã hoàn tiền", "Refund completed"),
      tone: "border-emerald-200 bg-emerald-50 text-emerald-800",
    };
    if (refund.payoutReconciliationRequired || refund.needsPayoutReview) return {
      label: localize("Khách sạn đang kiểm tra giao dịch ngân hàng", "The hotel is checking the bank transfer"),
      tone: "border-amber-200 bg-amber-50 text-amber-900",
    };
    if (status === "AWAITING_CUSTOMER_INFO" && refund.recipientLocked) return {
      label: localize("Tài khoản đã khóa, chờ khách sạn kiểm tra", "Account locked for hotel review"),
      tone: "border-amber-200 bg-amber-50 text-amber-900",
    };
    if (refund.waitingForRecipientCorrection) return {
      label: localize("Chờ bạn sửa tài khoản", "Waiting for you to correct the account"),
      tone: "border-amber-200 bg-amber-50 text-amber-900",
    };
    if (needsAccount(refund)) return {
      label: localize("Cần tài khoản cho khoản hoàn này", "Account needed for this refund"),
      tone: "border-amber-200 bg-amber-50 text-amber-900",
    };
    if (status === "REQUESTED" || status === "READY_FOR_MANUAL_TRANSFER") return {
      label: localize("Chờ hoàn tiền", "Awaiting refund"), tone: "border-sky-200 bg-sky-50 text-sky-800",
    };
    if (status === "FAILED" || status === "MANUAL_REVIEW") return {
      label: localize("Cần khách sạn kiểm tra", "Hotel review required"),
      tone: "border-rose-200 bg-rose-50 text-rose-800",
    };
    if (status === "AWAITING_CUSTOMER_INFO") return {
      label: localize("Chờ thông tin nhận tiền", "Awaiting payout details"),
      tone: "border-amber-200 bg-amber-50 text-amber-900",
    };
    return {
      label: localize("Đang xử lý", "In progress"),
      tone: "border-sky-200 bg-sky-50 text-sky-800",
    };
  };

  const formatTime = (value?: string) => value
    ? new Intl.DateTimeFormat(localeTag, { dateStyle: "medium", timeStyle: "short" }).format(new Date(value))
    : "—";

  return (
    <section data-keep-clear-on-mobile data-refund-progress tabIndex={-1} className="scroll-mt-28 rounded-xl border border-[#0F2A43]/10 bg-white p-4 sm:p-5" aria-labelledby={titleId}>
      <div className="flex flex-wrap items-end justify-between gap-2">
        <div>
          <p className="text-xs font-bold text-[#80632F]">{localize("Hoàn tiền", "Refund")}</p>
          <h4 id={titleId} className="mt-1 text-base font-bold text-[#0F2A43]">{localize("Tiến độ và đối soát", "Progress and reconciliation")}</h4>
        </div>
        <p className="text-xs text-[#66727C]">{localize("Thông tin do khách sạn xác nhận", "Confirmed by the hotel")}</p>
      </div>

      <div className="mt-4 space-y-3">
        {refunds.map((refund, index) => {
          const status = statusMeta(refund);
          const isBankTransfer = refund.channel === "MANUAL_BANK_TRANSFER";
          const isFallback = refund.completionMethod === "MANUAL_FALLBACK";
          return (
            <article data-needs-account={needsAccount(refund) ? "" : undefined} tabIndex={-1} key={refund.refundId || `${refund.channel}-${refund.requestedAt || index}`} className="scroll-mt-28 rounded-lg border border-[#0F2A43]/10 bg-[#F1F0EA] p-3 [overflow-wrap:anywhere] sm:p-4">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div>
                  <p className="text-sm font-bold text-[#0F2A43]">
                    {isFallback ? localize("Hoàn chuyển khoản dự phòng", "Manual bank refund") : isBankTransfer
                      ? localize("Hoàn qua QR", "QR refund")
                      : refund.channel === "CASH_AT_COUNTER"
                        ? localize("Tiền mặt tại quầy", "Cash at the front desk")
                        : localize("Phương thức thanh toán ban đầu", "Original payment method")}
                  </p>
                  <p className="mt-1 text-xs text-[#66727C]">
                    {refund.status === "SUCCEEDED"
                      ? `${localize("Xác nhận hoàn lúc", "Confirmed at")} ${formatTime(refund.completedAt || refund.transferredAt)}`
                      : `${localize("Tạo yêu cầu lúc", "Requested at")} ${formatTime(refund.requestedAt)}`}
                  </p>
                  {isFallback && refund.transferredAt && <p className="mt-1 text-xs text-[#66727C]">{localize("Thời điểm chuyển", "Transfer time")} · {formatTime(refund.transferredAt)}</p>}
                  {refund.refundCode && <p className="mt-1 break-all text-xs font-semibold text-[#66727C]">{localize("Mã hoàn tiền", "Refund code")} · {refund.refundCode}</p>}
                </div>
                <div className="text-right">
                  <p className="font-bold tabular-nums text-[#0F2A43]">{formatVND(refund.amount)}</p>
                  <span className={`mt-1 inline-flex rounded-full border px-2.5 py-1 text-[11px] font-bold ${status.tone}`}>{status.label}</span>
                </div>
              </div>

              {recipientAvailable(refund) ? (
                <div className="mt-3">
                  <RefundRecipientForm reservationId={reservationId} refundId={refund.refundId}
                    guestToken={guestToken || undefined} route="MANUAL_BANK_TRANSFER"
                    status={refund.bankSummary ? "SUBMITTED" : "REQUIRED"} bankSummary={refund.bankSummary}
                    correctionRequested={refund.waitingForRecipientCorrection} onSaved={onSaved} />
                </div>
              ) : isBankTransfer && refund.status !== "CANCELLED" && (
                <p className="mt-2 text-sm text-[#0F2A43]">
                  {refund.bankSummary} {refund.recipientLocked && refund.status !== "SUCCEEDED" && localize("Tài khoản đã khóa.", "Account locked.")}
                </p>
              )}
              {isBankTransfer && refund.status === "SUCCEEDED" && refund.proofImageUrl && (
                <CustomerReceipt path={refund.proofImageUrl} type={refund.proofContentType} guestToken={guestToken} />
              )}

              {isBankTransfer && refund.status === "SUCCEEDED" && !refund.proofImageUrl && (
                <p className="mt-3 rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-xs font-medium text-amber-900">
                  {refund.completionMethod === "SEPAY_WEBHOOK"
                    ? localize("Hệ thống đã đối chiếu khoản hoàn với giao dịch tiền ra qua SePay.", "The refund was matched to the outgoing bank transfer through SePay.")
                    : localize("Hồ sơ khoản hoàn này chưa lưu ảnh biên lai.", "This refund record has no receipt image.")}
                </p>
              )}
              {refund.channel === "CASH_AT_COUNTER" && refund.status === "SUCCEEDED" && (
                <p className="mt-3 text-xs font-medium text-[#66727C]">{localize("Khách sạn đã xác nhận giao tiền mặt tại quầy; kênh này không yêu cầu ảnh biên lai.", "The hotel confirmed the cash handover at the front desk; no receipt image is required for this channel.")}</p>
              )}
            </article>
          );
        })}
      </div>
    </section>
  );
}

function CustomerReceipt({ path, type, guestToken }: { path: string; type?: string; guestToken?: string | null }) {
  const { localize } = useLanguage();
  const url = useReceiptUrl(path, guestToken);
  if (!url) return <p role="status" className="mt-2 text-sm">{url === "" ? localize("Không tải được biên lai.", "Unable to load receipt.") : localize("Đang tải biên lai…", "Loading receipt…")}</p>;
  return (
    <div className="mt-4 grid gap-3 border-t border-[#0F2A43]/10 pt-4 sm:grid-cols-[7rem_minmax(0,1fr)] sm:items-center">
                  {type !== "application/pdf" && <a href={url} target="_blank" rel="noreferrer" className="block overflow-hidden rounded-lg border border-[#0F2A43]/10 bg-white focus:outline-none focus:ring-2 focus:ring-[#B8944F]">
                    <Image src={url} alt={localize("Biên lai hoàn tiền của khách sạn", "Hotel refund receipt")} width={400} height={300} unoptimized className="aspect-[4/3] h-full w-full object-cover" />
                  </a>}
                  <div>
                    <p className="text-sm font-bold text-[#0F2A43]">{localize("Biên lai chuyển khoản", "Transfer receipt")}</p>
                    <a href={url} target="_blank" rel="noreferrer" className="mt-2 inline-flex min-h-11 items-center text-sm font-bold text-[#0F2A43] underline decoration-[#B8944F] underline-offset-4">
                      {localize("Xem minh chứng", "View proof")}
                    </a>
                  </div>
                </div>
  );
}
