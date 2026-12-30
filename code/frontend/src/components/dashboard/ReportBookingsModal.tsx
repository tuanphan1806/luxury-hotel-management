"use client";

import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import ViewportModal from "@/components/UI/ViewportModal";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import ReservationInvoiceModal, { type ReservationInvoice } from "@/components/reservations/ReservationInvoiceModal";
import { apiClient, getApiErrorMessage, getApiErrorStatus } from "@/lib/api";
import {
  apiData,
  movementValues,
  type MovementEntry,
  type ReportMetric,
  type ReservationMoneyEntry,
  type MoneyReport,
  type ReservationRevenueEntry,
  type ReservationRevenuePage,
} from "@/lib/business-statistics";

type ReportPage = Omit<ReservationRevenuePage, "content"> & {
  content: Array<ReservationRevenueEntry | MovementEntry>;
};

type Props = {
  metric: ReportMetric;
  report: MoneyReport;
  periodLabel: string;
  bookingOpen: boolean;
  onShowBooking: (entry: ReservationMoneyEntry) => void;
  onClose: () => void;
  onRefresh: () => void;
};

const control = "min-h-11 rounded-lg px-3 text-xs font-bold transition focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#80632F] disabled:opacity-50";
const outline = `${control} border border-[#0F2A43]/20 bg-white hover:border-[#B8944F] hover:bg-[#FBFAF6]`;

export default function ReportBookingsModal({
  metric, report, periodLabel, bookingOpen, onShowBooking, onClose, onRefresh,
}: Props) {
  const { localeTag, localize } = useLanguage();
  const { from, to, granularity, invoices, totals } = report;
  const revenue = metric === "REVENUE";
  const net = metric === "NET";
  const total = revenue ? invoices?.recognizedRevenue : movementValues(metric, totals).total;
  const count = revenue ? invoices?.invoiceCount
    : net ? totals.paymentCount + totals.refundCount
    : metric === "INCOME" ? totals.paymentCount : totals.refundCount;
  const labels = {
    INCOME: {
      title: localize("Chi tiết tổng thu", "Payments received"),
      date: localize("Ngày thu tiền", "Payment dates"),
      last: localize("Thu gần nhất", "Last payment"),
      amount: localize("Tổng thu", "Received"),
      empty: localize("Không có giao dịch thu trong kỳ này.", "No payments in this period."),
    },
    REFUND: {
      title: localize("Chi tiết tổng hoàn tiền", "Refund details"),
      date: localize("Ngày hoàn tiền", "Refund dates"),
      last: localize("Hoàn gần nhất", "Last refund"),
      amount: localize("Tổng hoàn", "Refunded"),
      empty: localize("Không có khoản hoàn nào đã hoàn tất trong kỳ này.", "No completed refunds in this period."),
    },
    NET: {
      title: localize("Chi tiết thu ròng", "Net receipts details"),
      date: localize("Ngày thu và hoàn tiền", "Payment and refund dates"),
      last: localize("Phát sinh gần nhất", "Last activity"),
      amount: localize("Thu ròng", "Net receipts"),
      empty: localize("Không có giao dịch thu hoặc hoàn tiền trong kỳ này.", "No payments or refunds in this period."),
    },
    REVENUE: {
      title: localize("Chi tiết doanh thu ghi nhận", "Recognized revenue details"),
      date: localize("Ngày xuất hóa đơn", "Invoice dates"),
      last: localize("Thời gian xuất", "Issued at"),
      amount: localize("Doanh thu", "Revenue"),
      empty: localize("Chưa có hóa đơn nào được xuất trong kỳ này.", "No invoices were issued in this period."),
    },
  }[metric];
  const searchLabel = revenue ? localize("Mã đơn hoặc số hóa đơn", "Booking or invoice number")
    : metric === "INCOME" ? localize("Mã đơn", "Booking code")
    : localize("Mã đơn / hoàn chưa ghép", "Booking / unlinked refund");
  const firstLabel = net ? localize("Đã thu", "Received") : localize("Tiền mặt", "Cash");
  const secondLabel = net ? localize("Đã hoàn", "Refunded") : localize("Chuyển khoản", "Bank transfer");
  const [draft, setDraft] = useState("");
  const [filter, setFilter] = useState({ q: "", page: 0 });
  const [result, setResult] = useState<ReportPage | null>(null);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<{ invoice: ReservationInvoice; trigger: HTMLButtonElement } | null>(null);
  const [opening, setOpening] = useState<number | null>(null);
  const [invoiceError, setInvoiceError] = useState("");
  const invoiceRequest = useRef<AbortController | null>(null);
  const list = useRef<HTMLDivElement>(null);
  const money = new Intl.NumberFormat(localeTag, { style: "currency", currency: "VND", maximumFractionDigits: 0 });
  const dateTime = new Intl.DateTimeFormat(localeTag, {
    timeZone: "Asia/Ho_Chi_Minh", day: "2-digit", month: "2-digit", year: "numeric",
    hour: "2-digit", minute: "2-digit",
  });

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setResult(null);
    setError("");
    setInvoiceError("");
    setOpening(null);
    if (list.current) list.current.scrollTop = 0;

    // Invoice dates and cash movement dates can fall in different periods.
    // Do not reuse the timeline's search, pagination or per-day grouping.
    const endpoint = revenue ? "/api/admin/statistics/reservations" : "/api/admin/statistics/money/reservations";
    apiClient.get<{ data: ReportPage }>(endpoint, {
      params: { from, to, ...(revenue ? { granularity } : { metric }), q: filter.q || undefined, page: filter.page, size: 20 },
      signal,
    }).then(response => {
      if (!signal.aborted) setResult(apiData(response));
    }).catch(reason => {
      if (signal.aborted) return;
      setError(getApiErrorStatus(reason) === 403
        ? localize("Chỉ quản trị viên được xem báo cáo tài chính.", "Only administrators can view financial reports.")
        : getApiErrorMessage(reason, localize("Không thể tải danh sách đơn.", "Unable to load bookings.")));
    });
    return () => {
      controller.abort();
      invoiceRequest.current?.abort();
    };
  }, [from, to, granularity, filter, metric, revenue, count, total, localize]);

  const openInvoice = async (entry: ReservationRevenueEntry, trigger: HTMLButtonElement) => {
    invoiceRequest.current?.abort();
    const controller = new AbortController();
    invoiceRequest.current = controller;
    const { signal } = controller;
    setOpening(entry.reservationId);
    setInvoiceError("");
    try {
      const response = await apiClient.get<{ data: ReservationInvoice }>(
        `/api/reservations/${entry.reservationId}/invoice`, { signal },
      );
      if (signal.aborted) return;
      const invoice = apiData(response);
      if (invoice.invoiceNumber !== entry.invoiceNumber || invoice.reservationId !== entry.reservationId) {
        setInvoiceError(localize("Hóa đơn không khớp với đơn đã chọn.", "The invoice does not match this booking."));
        return;
      }
      setPreview({ invoice, trigger });
    } catch (reason) {
      if (!signal.aborted) {
        setInvoiceError(getApiErrorMessage(reason, localize("Không thể mở hóa đơn. Hãy thử lại.", "Unable to open the invoice. Try again.")));
      }
    } finally {
      if (!signal.aborted) setOpening(null);
    }
  };

  // Never compare a filtered result or a single page with the entire period.
  const changed = result && !filter.q && (revenue
    ? result.totalElements !== count
    : result.totalElements === result.content.length && result.content.reduce((sum, entry) =>
        sum + ("amounts" in entry ? movementValues(metric, entry.amounts).total : 0), 0) !== total);
  const countText = count?.toLocaleString(localeTag);
  const subtitle = revenue
    ? localize(`${countText} hóa đơn trong kỳ`, `${countText} ${count === 1 ? "invoice" : "invoices"} in period`)
    : localize(`${countText} ${metric === "REFUND" ? "khoản hoàn" : "giao dịch"} trong kỳ`,
        `${countText} ${count === 1 ? "transaction" : "transactions"} in period`);
  return (
    <>
      <ViewportModal
        open
        ariaModal={!preview && !bookingOpen}
        onClose={onClose}
        labelledBy="report-bookings-heading"
        panelClassName={revenue ? "max-w-4xl text-[#0F2A43]" : "max-w-5xl text-[#0F2A43]"}
        backdropClassName="finance-report-no-print bg-[#091E30]/60"
      >
        <header className="relative shrink-0 border-b border-[#0F2A43]/10 bg-[#FBFAF6] px-4 py-4 sm:px-6 sm:py-5">
          <div className="flex flex-wrap items-center justify-between gap-x-6 gap-y-2 pr-10 sm:pr-14">
            <div>
              <h2 id="report-bookings-heading" className="text-lg font-bold leading-snug sm:text-xl">
                {labels.title}
              </h2>
              <p className="mt-1 text-xs font-medium text-[#566575]">
                {labels.date} · {periodLabel}
              </p>
            </div>
            <div className="sm:text-right">
              <p className="text-xl font-extrabold tabular-nums sm:text-2xl">{total == null ? "—" : money.format(total)}</p>
              <p className="mt-0.5 text-xs font-semibold text-[#775623]">
                {subtitle}
              </p>
            </div>
          </div>
          <button type="button" aria-label={revenue ? localize("Đóng chi tiết doanh thu", "Close revenue details") : localize("Đóng danh sách đơn", "Close bookings")} onClick={onClose}
            className="absolute right-2 top-3 flex h-11 w-11 items-center justify-center rounded-full text-2xl text-[#526473] hover:bg-[#0F2A43]/5 focus-visible:outline-[#80632F] sm:right-4 sm:top-5">
            ×
          </button>
        </header>

        <form className="flex shrink-0 flex-wrap items-center gap-2 border-b border-[#0F2A43]/10 px-4 py-3 sm:px-6"
          onSubmit={event => {
            event.preventDefault();
            setFilter({ q: draft.trim(), page: 0 });
          }}>
          <input type="search" value={draft} maxLength={100}
            onChange={event => setDraft(event.target.value)}
            aria-label={revenue ? localize("Tìm theo mã đơn hoặc số hóa đơn", "Search booking or invoice number") : localize("Tìm theo " + searchLabel.toLowerCase(), "Search " + searchLabel.toLowerCase())}
            placeholder={searchLabel}
            className="min-h-11 min-w-0 flex-1 rounded-lg border border-[#0F2A43]/20 bg-white px-3 text-sm focus:border-[#B8944F] focus:outline-none focus:ring-1 focus:ring-[#B8944F] sm:max-w-sm"
          />
          <button type="submit" className={`${control} bg-[#0F2A43] text-white hover:bg-[#173D5F] sm:px-5`}>
            {localize("Tìm", "Search")}
          </button>
          {filter.q && (
            <button type="button" className={outline} onClick={() => {
              setDraft("");
              setFilter({ q: "", page: 0 });
            }}>
              {localize("Xóa lọc", "Clear")}
            </button>
          )}
        </form>
        {invoiceError && <p role="alert" className="bg-rose-50 px-4 py-3 text-sm text-rose-800 sm:px-6">{invoiceError}</p>}

        <div ref={list} className="lux-scrollbar min-h-0 overflow-y-auto overscroll-contain">
          {error || changed ? (
            <div role="alert" className="px-4 py-8 text-center text-sm">
              <p>{error || localize("Số liệu trong kỳ đã thay đổi. Hãy cập nhật báo cáo.", "Figures have changed. Refresh the report.")}</p>
              <button type="button" className={`${outline} mt-4`} onClick={() => {
                if (changed) onRefresh();
                setFilter({ ...filter });
              }}>
                {changed ? localize("Cập nhật báo cáo", "Refresh report") : localize("Thử lại", "Retry")}
              </button>
            </div>
          ) : !result ? (
            <p role="status" className="p-8 text-center text-sm">{localize("Đang tải danh sách đơn…", "Loading bookings…")}</p>
          ) : !result.content.length ? (
            <p role="status" className="p-8 text-center text-sm">
              {filter.q
                ? localize("Không tìm thấy kết quả phù hợp trong kỳ này.", "No matching results in this period.")
                : labels.empty}
            </p>
          ) : (
            <table className="block w-full text-left text-sm md:table">
              <thead className="sticky top-0 hidden bg-[#F5F3ED] text-xs text-[#526473] md:table-header-group">
                <tr>
                  <th scope="col" className="py-3 pl-6">{localize("Mã đơn", "Booking")}</th>
                  {revenue && <th scope="col" className="px-2 py-3">{localize("Số hóa đơn", "Invoice")}</th>}
                  <th scope="col" className="px-2 py-3">{labels.last}</th>
                  {!revenue && <>
                    <th scope="col" className="px-2 py-3 text-right">{firstLabel}</th>
                    <th scope="col" className="px-2 py-3 text-right">{secondLabel}</th>
                  </>}
                  <th scope="col" className="px-2 py-3 text-right">{labels.amount}</th>
                  <th scope="col" className="pr-6"><span className="sr-only">{localize("Thao tác", "Actions")}</span></th>
                </tr>
              </thead>
              <tbody className="block divide-y divide-[#0F2A43]/10 md:table-row-group">
                {result.content.map(entry => {
                  const isInvoice = "invoiceNumber" in entry;
                  const unlinked = "unlinkedRefundCode" in entry;
                  const code = unlinked ? entry.unlinkedRefundCode : entry.reservationCode;
                  const at = isInvoice ? entry.issuedAtUtc : entry.lastMovementAtUtc;
                  const values = !isInvoice && !revenue ? movementValues(metric, entry.amounts) : null;
                  const amount = isInvoice ? entry.recognizedRevenue : values?.total;
                  return (
                    <tr key={code} className="grid grid-cols-[minmax(0,1.2fr)_minmax(0,1fr)] items-center gap-x-2 px-4 py-2 hover:bg-[#FBFAF6] md:table-row">
                      <th scope="row" className="min-w-0 text-left md:pl-6">
                        {unlinked ? (
                          <div className="py-2 text-xs font-bold [overflow-wrap:anywhere]">
                            {code}
                            <span className="block font-medium text-[#775623]">{localize("Hoàn chưa ghép đơn", "Unlinked refund")}</span>
                          </div>
                        ) : (
                          <Link href={`/dashboard/reservations?reservationCode=${encodeURIComponent(code)}`}
                            className="inline-flex min-h-11 items-center text-[13px] font-bold underline decoration-[#B8944F] underline-offset-4 [overflow-wrap:anywhere] hover:text-[#775623]">
                            {code}
                          </Link>
                        )}
                      </th>
                      {isInvoice && (
                        <td className="col-start-1 row-start-2 text-xs text-[#526473] [overflow-wrap:anywhere] md:px-2 md:text-sm">
                          <span className="md:hidden">{localize("HĐ", "Invoice")} </span>{entry.invoiceNumber}
                        </td>
                      )}
                      <td className={`col-start-1 py-1 text-xs tabular-nums text-[#526473] md:px-2 ${isInvoice ? "row-start-3" : "row-start-2"}`}>
                        <time dateTime={at}>{dateTime.format(new Date(at))}</time>
                      </td>
                      {values && <>
                        <td className="col-start-1 row-start-3 py-2 text-xs tabular-nums md:px-2 md:text-right md:text-sm">
                          <span className="block text-[11px] text-[#526473] md:hidden">{firstLabel}</span>
                          {money.format(values.first)}
                        </td>
                        <td className="col-start-2 row-start-3 py-2 text-right text-xs tabular-nums md:px-2 md:text-sm">
                          <span className="block text-[11px] text-[#526473] md:hidden">{secondLabel}</span>
                          {money.format(values.second)}
                        </td>
                      </>}
                      <td className={`col-start-2 row-start-1 text-right font-bold tabular-nums [overflow-wrap:anywhere] md:px-2 ${metric === "REFUND" || (amount ?? 0) < 0 ? "text-rose-700" : metric === "INCOME" ? "text-emerald-800" : ""}`}>
                        {amount == null ? "—" : money.format(amount)}
                      </td>
                      <td className={`col-start-2 row-start-2 text-right md:py-1 md:pr-4 ${isInvoice ? "row-span-2" : ""}`}>
                        {isInvoice ? (
                          <button type="button"
                            aria-label={`${localize("Xem hóa đơn", "View invoice")} ${entry.invoiceNumber}`}
                            aria-haspopup="dialog"
                            aria-busy={opening === entry.reservationId}
                            onClick={event => void openInvoice(entry, event.currentTarget)}
                            className={`${control} text-[#775623] hover:bg-[#F8F3E8]`}>
                            {opening === entry.reservationId
                              ? localize("Đang mở…", "Opening…")
                              : localize("Xem hóa đơn", "View invoice")}
                          </button>
                        ) : !unlinked && (
                          <button type="button" aria-haspopup="dialog"
                            aria-label={`${localize("Xem chi tiết", "View details")} ${code}`}
                            onClick={() => onShowBooking(entry)}
                            className={`${control} text-[#775623] hover:bg-[#F8F3E8]`}>
                            {localize("Xem chi tiết", "View details")}
                          </button>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          )}
        </div>
        {result && !changed && result.totalElements > 0 && (
          <footer className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-[#0F2A43]/10 bg-[#FBFAF6] px-4 py-3 text-xs font-medium sm:px-6">
            <span aria-live="polite" className="tabular-nums text-[#526473]">
              {result.page * result.size + 1}–{result.page * result.size + result.content.length} / {result.totalElements.toLocaleString(localeTag)} {revenue || metric === "INCOME" ? localize("đơn", "bookings") : localize("dòng", "rows")}
            </span>
            {result.totalPages > 1 && (
              <div className="flex gap-2">
                <button type="button" disabled={!result.page} className={outline}
                  onClick={() => setFilter({ ...filter, page: result.page - 1 })}>
                  {localize("Trước", "Previous")}
                </button>
                <button type="button" disabled={result.page + 1 >= result.totalPages} className={outline}
                  onClick={() => setFilter({ ...filter, page: result.page + 1 })}>
                  {localize("Sau", "Next")}
                </button>
              </div>
            )}
          </footer>
        )}
      </ViewportModal>
      {preview && (
        <ReservationInvoiceModal invoice={preview.invoice} returnFocusTo={preview.trigger} onClose={() => setPreview(null)} />
      )}
    </>
  );
}
