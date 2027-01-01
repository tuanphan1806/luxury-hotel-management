"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorStatus } from "@/lib/api";
import { formatVND } from "@/lib/checkout-reconciliation";

const path = "/api/payments/sepay/events/review";

export interface SePayReviewEvent {
  eventVersion?: number;
  cancellationDebit?: boolean;
  awaitingEvidence?: boolean;
  disputedRefundCodes?: string[];
  linkedCompletionPending?: boolean;
  eventId: string;
  providerEventId: string;
  providerReference?: string;
  bankReferenceCode?: string;
  transferType?: string;
  amount?: number;
  paymentTransactionId?: string;
  paymentCode?: string;
  providerOccurredAt?: string;
  providerOccurredAtUtc?: string;
  accountNumberMasked?: string;
  message?: string;
  status?: "REVIEW_REQUIRED" | "PROCESSED" | "IGNORED";
  reviewNote?: string;
  createdAt?: string;
}

export type SePayActionKind = "MATCH" | "RECOVER" | "REFUND" | "IGNORE";

interface ReviewPage {
  items: SePayReviewEvent[];
  total: number;
  pages: number;
}

const initialFilter = { q: "", page: 0 };

async function readReviewPage(params: { q: string; page: number; size: number }) {
  const { data } = await apiClient.get<ReviewPage>(path, { params });
  if (!Array.isArray(data?.items) || !Number.isInteger(data.total) || !Number.isInteger(data.pages)) {
    throw new Error("Invalid review page");
  }
  return data;
}

export function useReviewQueue() {
  // undefined before the first result, null while changing a visible search or page.
  const [result, setResult] = useState<ReviewPage | null>();
  const [error, setError] = useState<number>();
  const [filter, setFilter] = useState(initialFilter);
  const queryRef = useRef(filter);
  const revision = useRef(0);
  const reload = useCallback(async (source: "refresh" | "filter" = "refresh") => {
    const version = ++revision.current;
    const params = { ...queryRef.current, size: 10 };
    setError(undefined);
    try {
      const data = await readReviewPage(params);
      if (version !== revision.current) return;
      // After a review action the last match may also be the last pending transfer.
      // Confirm this on refresh only, never on each search keystroke.
      if (source === "refresh" && params.q.trim() && data.total === 0) {
        const unfiltered = await readReviewPage({ ...initialFilter, size: 1 });
        if (version !== revision.current) return;
        if (unfiltered.total === 0) {
          queryRef.current = initialFilter;
          setFilter(initialFilter);
          setResult(unfiltered);
          return;
        }
      }
      if (params.page > 0 && params.page >= data.pages) {
        queryRef.current = { q: params.q, page: Math.max(0, data.pages - 1) };
        setResult(null);
        setFilter(queryRef.current);
        return;
      }
      setResult(data);
    } catch (err) {
      if (version !== revision.current) return;
      setResult(undefined);
      setError(getApiErrorStatus(err) || 0);
    }
  }, []);
  const change = (q: string, page = 0) => {
    ++revision.current;
    queryRef.current = { q, page };
    setFilter(queryRef.current);
    setError(undefined);
    setResult(null);
  };
  // Only debounce user edits and page changes. The dashboard owns the initial read.
  useEffect(() => {
    if (filter === initialFilter) return;
    const timer = window.setTimeout(() => void reload("filter"), 220);
    return () => window.clearTimeout(timer);
  }, [filter, reload]);
  return { filter, change, result, error, reload };
}

const time = (event: SePayReviewEvent, locale: string) => {
  const utc = event.providerOccurredAtUtc;
  return utc && Number.isFinite(Date.parse(utc))
    ? new Date(utc).toLocaleString(locale, { dateStyle: "short", timeStyle: "medium", timeZone: "Asia/Ho_Chi_Minh" }) + " (GMT+7)"
    : event.providerOccurredAt || "—";
};

type Props = {
  queue: ReturnType<typeof useReviewQueue>;
  isAdmin: boolean;
  isActionLoading: boolean;
  openSePayAction: (event: SePayReviewEvent, kind: SePayActionKind) => void;
};

export function SePayReviewQueue({ queue, isAdmin, isActionLoading, openSePayAction }: Props) {
  const { filter: { q, page }, change, result, error, reload } = queue;
  const { localize, localeTag } = useLanguage();
  const button = "min-h-11 rounded-lg border border-[#0F2A43]/25 bg-white px-3 font-bold text-[#0F2A43] disabled:opacity-50";
  const loadError = error !== undefined ? (
    <div role="alert" className="flex flex-wrap items-center justify-between gap-2 rounded-xl bg-amber-50 px-4 py-2 text-sm text-amber-900 [.hotel-dark-mode_&]:bg-amber-950 [.hotel-dark-mode_&]:text-amber-200">
      {error === 401 || error === 403
        ? localize("Bạn không có quyền xem giao dịch chờ đối soát.", "Access to bank reviews denied.")
        : localize("Chưa tải được giao dịch chờ đối soát.", "Could not load bank reviews.")}
      <button type="button" className={button} onClick={() => void reload()}>{localize("Thử lại", "Retry")}</button>
    </div>
  ) : null;

  // A filtered total of zero says nothing about the rest of the queue.
  if (!q.trim() && (result === undefined || result?.total === 0)) return loadError;

  return (
    <section data-keep-clear-on-mobile data-keep-clear-corner className="rounded-xl border border-rose-200 bg-rose-50/70 p-4 text-sm text-[#0F2A43] [overflow-wrap:anywhere] [.hotel-dark-mode_&]:border-rose-300/40 [.hotel-dark-mode_&]:bg-[var(--ops-surface-muted)]" aria-labelledby="sepay-review-title">
      <h2 id="sepay-review-title" className="text-lg font-bold">{localize("Giao dịch ngân hàng cần đối soát", "Bank transactions requiring review")}</h2>
      <p className="mt-1 text-sm">{localize("Tìm trên toàn bộ danh sách chờ SePay. Kiểm tra chứng từ và thời điểm trước khi ghép.", "Search all pending SePay reviews. Check the receipt and time before matching.")}</p>
      <div className="my-3 flex flex-wrap items-end gap-2">
        <label className="min-w-0 grow font-semibold">
          {localize("Mã giao dịch, mã sự kiện hoặc tham chiếu", "Payment code, event ID or reference")}
          <input type="search" value={q} maxLength={128} onChange={e => change(e.target.value)}
            className="mt-1 block min-h-11 w-full rounded-lg border px-3 font-mono" />
        </label>
        <button type="button" className={button} onClick={() => change("")} disabled={!q}>{localize("Xóa lọc", "Clear filter")}</button>
      </div>
      {loadError ?? (
        <div className="mb-3 flex flex-wrap items-center gap-2">
          <p role="status" className="mr-auto font-semibold">
            {!result ? localize("Đang tìm…", "Searching…")
              : result.total === 0 ? localize("Không tìm thấy giao dịch phù hợp.", "No matching transactions.")
              : [result.total, localize("giao dịch", result.total === 1 ? "transaction" : "transactions"), "·", localize("Trang", "Page"), page + 1, "/", result.pages].join(" ")}
          </p>
          {result && result.pages > 1 && <>
            <button type="button" className={button} disabled={page === 0} onClick={() => change(q, page - 1)}>{localize("Trước", "Previous")}</button>
            <button type="button" className={button} disabled={page + 1 >= result.pages} onClick={() => change(q, page + 1)}>{localize("Sau", "Next")}</button>
          </>}
        </div>
      )}
      <div className="grid gap-3 lg:grid-cols-2">
        {result?.items.map((event) => (
          <article key={event.eventId} className="rounded-lg border border-rose-200 bg-white p-4 [.hotel-dark-mode_&]:border-rose-300/40">
            <div className="flex flex-wrap items-start justify-between gap-2">
              <div>
                <p className="text-xs font-bold uppercase tracking-wider text-rose-700 [.hotel-dark-mode_&]:text-rose-200">{localize("Chờ đối soát", "Awaiting review")}</p>
                <p className="mt-1 break-all font-mono text-xs font-semibold text-[#0F2A43]">{event.providerReference || event.providerEventId}</p>
              </div>
              <p className="font-bold tabular-nums text-rose-800 [.hotel-dark-mode_&]:text-rose-200">{event.amount == null ? "—" : formatVND(event.amount)}</p>
            </div>
            <dl className="mt-3 grid gap-1 text-xs text-[#66727C]">
              <div>
                <dt className="inline">{localize("Mã sự kiện", "Event ID")}</dt>
                <dd className="inline"><span aria-hidden="true"> · </span>{event.providerEventId} · {event.eventId}</dd>
              </div>
              {event.bankReferenceCode && <div>
                <dt className="inline">{localize("Tham chiếu ngân hàng", "Bank reference")}</dt>
                <dd className="inline"><span aria-hidden="true"> · </span>{event.bankReferenceCode}</dd>
              </div>}
              {event.paymentTransactionId && <div>
                <dt className="inline">{localize("Mã giao dịch", "Transaction ID")}</dt>
                <dd className="inline"><span aria-hidden="true"> · </span>{event.paymentTransactionId}</dd>
              </div>}
              <div className="flex justify-between gap-4"><dt>{localize("Mã trích xuất", "Extracted code")}</dt><dd className="font-mono font-semibold">{event.paymentCode || "—"}</dd></div>
              <div className="flex justify-between gap-4"><dt>{localize("Loại giao dịch", "Transfer type")}</dt><dd className="font-semibold">{event.transferType?.toLowerCase() === "out" ? localize("Tiền ra", "Outgoing") : event.transferType?.toLowerCase() === "in" ? localize("Tiền vào", "Incoming") : localize("Chưa xác định", "Unknown")}</dd></div>
              <div className="flex justify-between gap-4"><dt>{localize("Tài khoản nhận", "Receiving account")}</dt><dd className="font-semibold">{event.accountNumberMasked || "—"}</dd></div>
              <div className="flex justify-between gap-4"><dt>{localize("Thời điểm ngân hàng", "Bank time")}</dt><dd className="text-right font-semibold">{time(event, localeTag)}</dd></div>
            </dl>
            <p className="mt-3 text-xs font-medium leading-5 text-[#66727C]">{event.message || localize("Chờ đối soát thủ công.", "Awaiting manual reconciliation.")}</p>
            {event.awaitingEvidence && !event.disputedRefundCodes?.length && <p className="mt-3 font-bold text-rose-900 [.hotel-dark-mode_&]:text-rose-200">
              {localize("Chờ chứng từ gốc từ SePay. Không thu hoặc chi lại.", "Awaiting the original SePay receipt. Do not collect or pay again.")}
            </p>}
            {event.disputedRefundCodes?.length ? <div className="mt-3 text-sm font-semibold text-rose-900 [.hotel-dark-mode_&]:text-rose-200">
                <p>{localize("Chứng từ mâu thuẫn. Tạm dừng chi các phiếu sau và báo quản lý kiểm tra giao dịch gốc.",
                  "Conflicting receipts. Pause these payouts and ask a manager to verify the original transaction.")}</p>
                <ul className="mt-1 break-all font-mono text-xs">
                  {event.disputedRefundCodes.map(code => <li key={code}>{code}</li>)}
                </ul>
              </div> : event.cancellationDebit ? <p className="mt-3 font-bold text-rose-900 [.hotel-dark-mode_&]:text-rose-200">
                {isAdmin ? localize("Đối chiếu trên phiếu hoàn cọc của đơn hủy.","Review this on the cancellation refund ticket.") :
                  localize("Liên hệ quản lý để đối soát trên phiếu hoàn cọc.","Ask a manager to review the deposit refund.")}
              </p> : !event.linkedCompletionPending && (!event.awaitingEvidence || event.transferType?.toLowerCase() === "in") &&
              <div className="mt-4 grid gap-2 sm:grid-cols-2">
              {!event.awaitingEvidence && event.transferType?.toLowerCase() === "in" && <>
                <button type="button" disabled={isActionLoading} onClick={() => openSePayAction(event, "MATCH")} className="min-h-10 rounded-lg bg-[#0F2A43] px-3 text-xs font-bold text-white disabled:opacity-50">
                  {localize("Ghép giao dịch", "Match payment")}
                </button>
                {isAdmin && <button type="button" disabled={isActionLoading} onClick={() => openSePayAction(event, "RECOVER")} className="min-h-10 rounded-lg bg-rose-800 px-3 text-xs font-bold text-white disabled:opacity-50">
                  {localize("Khôi phục có kiểm soát", "Controlled recovery")}
                </button>}
                <button type="button" disabled={isActionLoading} onClick={() => openSePayAction(event, "REFUND")} className="min-h-10 rounded-lg bg-amber-700 px-3 text-xs font-bold text-white disabled:opacity-50">
                  {localize("Tạo hoàn tiền", "Create refund")}
                </button>
              </>}
              <button type="button" disabled={isActionLoading} onClick={() => openSePayAction(event, "IGNORE")} className={`min-h-10 rounded-lg border border-rose-200 bg-white px-3 text-xs font-bold text-rose-800 [.hotel-dark-mode_&]:text-rose-200 disabled:opacity-50 ${event.transferType?.toLowerCase() === "out" ? "sm:col-span-2" : ""}`}>
                {event.transferType?.toLowerCase() === "out" ? localize("Đã đối soát thủ công", "Mark manually reviewed") : localize("Bỏ qua", "Ignore")}
              </button>
            </div>}
          </article>
        ))}
      </div>
    </section>
  );
}

interface MatchTarget {
  transactionId: string;
  transactionReference: string;
  reservationCode: string;
  status: string;
  amount: number;
  createdAt?: string;
}

export function MatchLookup({ value, onChange, disabled }: {
  value: string;
  onChange: (id: string) => void;
  disabled: boolean;
}) {
  const { localize: t } = useLanguage();
  const [code, setCode] = useState("");
  const [choices, setChoices] = useState<MatchTarget[]>();
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(false);
  const request = useRef(0);
  const lookup = async () => {
    if (disabled || !code.trim() || loading) return;
    const id = ++request.current;
    setLoading(true);
    setError("");
    setChoices(undefined);
    onChange("");
    try {
      const { data } = await apiClient.get<MatchTarget[]>(path, { params: { target: code.trim() } });
      if (id !== request.current) return;
      if (!Array.isArray(data)) throw new Error("Invalid lookup");
      setChoices(data);
    } catch (err) {
      if (id !== request.current) return;
      setError([401, 403].includes(getApiErrorStatus(err) || 0)
        ? t("Không có quyền tra cứu.", "Access denied.")
        : t("Chưa tải được giao dịch. Hãy thử tìm lại.", "Could not load transactions. Retry search."));
    } finally {
      if (id === request.current) setLoading(false);
    }
  };
  const names: Record<string, string> = {
    PENDING: t("Chờ thanh toán", "Pending"), CANCELLED: t("Đã hủy", "Cancelled"),
    FAILED: t("Thất bại", "Failed"), SUCCESS: t("Đã nhận tiền", "Received"),
    REFUND_PENDING: t("Chờ hoàn", "Refund pending"), REFUNDED: t("Đã hoàn", "Refunded"),
  };
  return (
    <fieldset disabled={disabled} className="min-w-0 space-y-2 text-sm">
      <label className="block font-semibold">
        {t("Mã thanh toán trên QR hoặc mã giao dịch nội bộ", "Exact QR payment code or internal transaction ID")}
        <input data-modal-autofocus value={code} maxLength={128} className="mt-2 block min-h-11 w-full rounded-lg border px-3 font-mono"
          onKeyDown={e => { if (e.key === "Enter") { e.preventDefault(); void lookup(); } }}
          onChange={e => {
            request.current++;
            setCode(e.target.value);
            setChoices(undefined);
            setLoading(false);
            setError("");
            onChange("");
          }} />
      </label>
      <button type="button" className="min-h-11 rounded-lg border px-4 font-bold disabled:opacity-50" disabled={!code.trim() || loading}
        onClick={() => void lookup()}>{t("Tìm giao dịch", "Find payment")}</button>
      <p role="status">{loading ? t("Đang tìm…", "Searching…") : error || (choices?.length === 0
        ? t("Không có giao dịch SePay khớp mã này.", "No SePay payment with this code.")
        : t("Đối chiếu đúng mã đơn và giao dịch rồi chọn.", "Check the booking and transaction codes before selecting."))}</p>
      {choices?.map(item => (
        <label key={item.transactionId} className="flex min-h-11 items-start gap-3 rounded-lg border p-3 [overflow-wrap:anywhere]">
          <input type="radio" name="paymentTarget" checked={value === item.transactionId} onChange={() => onChange(item.transactionId)} />
          <span>
            <strong>{item.reservationCode} · {item.transactionReference}</strong><br />
            {formatVND(item.amount)} · {names[item.status] || item.status} · {item.createdAt?.replace("T", " ")}<br />
            {item.transactionId}
          </span>
        </label>
      ))}
    </fieldset>
  );
}
