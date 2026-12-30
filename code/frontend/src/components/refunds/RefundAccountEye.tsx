"use client";

import { useEffect, useId, useState } from "react";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { useLanguage } from "@/components/i18n/LanguageProvider";

type Account = { bankName: string; accountHolderName: string; accountNumber: string };
type SavedVersion = { recipientId: string; bankSummary: string; savedAt: string; refundCode?: string };

export function RefundAccountEye({ url, label, summary }: { url: string; label: string; summary?: string }) {
  const { localize } = useLanguage();
  const [visible, setVisible] = useState<{ url: string; account: Account } | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const panelId = useId();
  const account = visible?.url === url ? visible.account : null;

  async function toggle() {
    if (account) { setVisible(null); return; }
    setError("");
    setLoading(true);
    try {
      const { data } = await apiClient.get<Account>(url);
      setVisible({ url, account: data });
    } catch (cause) {
      setError(getApiErrorMessage(cause, localize("Chưa xem được tài khoản. Hãy thử lại.", "Could not show account. Try again.")));
    } finally {
      setLoading(false);
    }
  }

  return <div className="my-2 text-sm">
    <p id={panelId + "-label"} className="font-semibold">{label}{summary && <span className="ml-2 font-normal">{summary}</span>}</p>
    <button type="button" aria-expanded={Boolean(account)} aria-controls={panelId} aria-describedby={panelId + "-label"} disabled={loading}
      onClick={() => void toggle()} className="inline-flex min-h-11 items-center gap-2 rounded-lg px-2 font-semibold text-[#0F2A43] underline focus-visible:outline-2">
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7">
        <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12Z"/><circle cx="12" cy="12" r="3"/>
        {account && <path d="m3 3 18 18"/>}
      </svg>
      {loading ? localize("Đang mở…", "Loading…") : account ? localize("Ẩn tài khoản", "Hide account") : localize("Xem tài khoản", "Show account")}
    </button>
    <div id={panelId} aria-live="polite">
      {account && <dl className="grid gap-1 rounded-lg bg-[#F1F0EA] p-3">
        <div><dt className="inline">{localize("Ngân hàng", "Bank")} · </dt><dd className="inline font-semibold">{account.bankName}</dd></div>
        <div><dt className="inline">{localize("Chủ tài khoản", "Account holder")} · </dt><dd className="inline break-words font-semibold">{account.accountHolderName}</dd></div>
        <div><dt className="inline">{localize("Số tài khoản", "Account number")} · </dt><dd className="inline break-all font-mono">{account.accountNumber}</dd></div>
      </dl>}
      {error && <p role="alert" className="text-rose-800">{error}</p>}
    </div>
  </div>;
}

export function RecipientVersionEye({ bookingId, value, label }: {
  bookingId: number; value?: Record<string, unknown>; label: string;
}) {
  if (typeof value?.recipientId !== "string") return null;
  return <RefundAccountEye url={`/api/reservation-operations/${bookingId}/recipient-history/${value.recipientId}`}
    label={label} summary={typeof value.bankSummary === "string" ? value.bankSummary : undefined}/>;
}

export function SavedRefundAccounts({ bookingId }: { bookingId: number }) {
  const { localize } = useLanguage();
  const [open, setOpen] = useState(false);
  const [versions, setVersions] = useState<SavedVersion[]>();
  const [error, setError] = useState("");
  const base = `/api/reservation-operations/${bookingId}/recipient-history`;
  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    setVersions(undefined); setError("");
    apiClient.get<SavedVersion[]>(base, { signal: controller.signal })
      .then(({ data }) => { if (!controller.signal.aborted) setVersions(data); })
      .catch(cause => { if (!controller.signal.aborted) setError(getApiErrorMessage(cause, localize("Chưa tải được lịch sử.", "Could not load history."))); });
    return () => controller.abort();
  }, [base, open, localize]);
  return <details className="mb-3 rounded-lg border p-3 text-sm" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary className="cursor-pointer py-2 font-bold">{localize("Các tài khoản khách đã lưu", "Saved recipient accounts")}</summary>
    {open && <>{error ? <p role="alert">{error}</p> : !versions ? <p role="status">{localize("Đang tải…", "Loading…")}</p>
      : versions.length === 0 ? <p>{localize("Khách chưa lưu tài khoản.", "No saved accounts.")}</p>
      : versions.map(v => <RefundAccountEye key={v.recipientId} url={base + "/" + v.recipientId} summary={v.bankSummary}
          label={[v.refundCode, new Date(v.savedAt).toLocaleString("vi-VN")].filter(Boolean).join(" · ")}/>)}</>}
  </details>;
}
