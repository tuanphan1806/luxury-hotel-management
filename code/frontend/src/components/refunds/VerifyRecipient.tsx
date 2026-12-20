"use client";

import React, { useState } from "react";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { formatVND } from "@/lib/checkout-reconciliation";

export interface PayoutInfo {
  cancellationReceipt?: import("@/lib/cancellation-payee").CancellationReceipt;
  refundId: string;
  refundVersion?: number;
  transactionId?: string;
  verificationRequired?: boolean;
  receiptPayer?: string;
  receiptPayerKey?: string;
  verifiedReceiver?: string;
  collectedByProxy?: boolean;
  mandate?: string;
  managerVerification?: boolean;
  amount: number;
  validUntil?: string;
  payoutStartedAt?: string;
  bankCode?: string;
  accountHolderName?: string;
  bankName?: string;
  accountNumber?: string;
}

const field = "mt-1 block min-h-11 w-full min-w-0 rounded-lg border border-[#D8DDE1] bg-white px-3 text-[#0F2A43]";
export const primary = "min-h-11 rounded-lg bg-[#0F2A43] px-4 py-2 text-sm font-bold text-white disabled:opacity-50";

export function VerifyRecipient({ item, manager, bank = false, refresh }: {
  item: PayoutInfo; manager: boolean; bank?: boolean; refresh: () => Promise<void>;
}) {
  const { localize: t } = useLanguage();
  const [proxy, setProxy] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const held = !!item.payoutStartedAt;
  const needed = item.verificationRequired;
  const canCheck = manager || (!bank && !!item.receiptPayer && !item.managerVerification && !held);
  const message = t("Chờ xác minh người nhận", "Recipient verification required");
  async function submit(event: React.FormEvent<HTMLFormElement>, revoke: boolean) {
    event.preventDefault();
    if (busy) return;
    const data = new FormData(event.currentTarget);
    const value = (key: string) => String(data.get(key) ?? "").trim();
    const payer = item.receiptPayer || value("payer");
    const receiver = bank ? item.accountHolderName : proxy ? value("receiver") : payer;
    const expires = value("expires");
    setBusy(true);
    setError("");
    try {
      await apiClient.post("/api/reservation-operations/refunds/" + item.refundId + "/verify-payout", {
        version: item.refundVersion, paymentId: item.transactionId, amount: item.amount, revoke,
        channel: bank ? "MANUAL_BANK_TRANSFER" : "CASH_AT_COUNTER",
        payer, payerKey: item.receiptPayerKey, receiver, receiverKey: proxy ? "PROXY" : item.receiptPayerKey,
        verified: data.has("verified"), basis: value("basis"), mandate: value("mandate"),
        expires: expires ? new Date(expires).toISOString() : null,
        verifiedUnpaid: data.has("unpaid"), reason: value("reason"),
        account: bank && !revoke ? { bankCode: item.bankCode, bankName: item.bankName,
          accountNumber: item.accountNumber, accountHolderName: item.accountHolderName } : undefined,
      });
      await refresh();
    } catch (e) {
      setError(getApiErrorMessage(e, t("Kiểm tra lại hồ sơ trước khi tiếp tục.", "Review this refund before proceeding.")));
    } finally { setBusy(false); }
  }
  if (!needed && !item.verifiedReceiver) return null;
  return <div className="space-y-2 break-words rounded-lg border border-amber-200 bg-amber-50 p-3 text-sm text-[#0F2A43]">
    <b>{needed ? message : t("Người nhận đã xác minh", "Verified recipient") + " · " + item.verifiedReceiver}</b>
    {item.receiptPayer && (needed || item.collectedByProxy) &&
      <p>{t("Người nộp gốc", "Original payer")} · {item.receiptPayer}</p>}
    {item.collectedByProxy && <p>{t("Nhận thay", "Delegated receipt")} · {item.mandate}</p>}
    {item.validUntil && <p>{t("Hiệu lực đến", "Valid until")} · {new Date(item.validUntil).toLocaleString("vi-VN", {timeZone:"Asia/Ho_Chi_Minh"})}</p>}
    {needed && !canCheck && <p>{t("Liên hệ quản lý đối chiếu chứng từ nguồn và quyền nhận. Chưa giao tiền.", "Ask a manager to check the receipt and entitlement. Do not pay.")}</p>}
    {needed && canCheck && <form className="grid min-w-0 gap-2" onSubmit={e=>void submit(e,false)}>
      {!item.receiptPayer && <label>{t("Người thực nộp theo chứng từ", "Payer on the source receipt")}
        <input name="payer" className={field} required minLength={2} maxLength={100} autoComplete="off"/></label>}
      <label>{t("Căn cứ đối chiếu nguồn và người nhận", "Receipt and identity evidence")}
        <input name="basis" className={field} required minLength={4} maxLength={220} autoComplete="off"/></label>
      {manager && <label><input type="checkbox" checked={proxy} onChange={e=>setProxy(e.target.checked)}/> {t("Có ủy quyền nhận thay", "Authorized proxy")}</label>}
      {manager && proxy && <>
        {!bank && <label>{t("Người được ủy quyền","Authorized recipient")}<input name="receiver" className={field} required minLength={2} maxLength={100}/></label>}
        <label>{t("Căn cứ ủy quyền", "Delegation evidence")}<input name="mandate" className={field} required maxLength={220}/></label>
        <label>{t("Hết hạn nếu có, giờ thiết bị", "Optional expiry in device time")}<input type="datetime-local" name="expires" className={field}/></label>
      </>}
      {held && <>
        <label>{t("Căn cứ chưa giao","Evidence of nonpayment")}<input required minLength={5} maxLength={220} className={field} name="reason"/></label>
        <label><input name="unpaid" type="checkbox" required/> {t("Đã dừng giao, chưa chi và không còn lệnh đang xử lý.","Previous handover stopped. No payment or active attempt.")}</label>
      </>}
      <label><input type="checkbox" name="verified" required/> {t("Đã đối chiếu đúng người, chứng từ và khoản tiền","Verified recipient, evidence and amount")} · {formatVND(item.amount)}</label>
      <button disabled={busy} className={primary}>{t("Xác minh người nhận","Verify recipient")}</button>
    </form>}
    {manager && !needed && (!bank || !held) && <details>
      <summary className="cursor-pointer py-2">{t("Thu hồi căn cứ trước chi","Revoke before payment")}</summary>
      <form onSubmit={e=>void submit(e,true)}>
        <label>{t("Lý do thu hồi","Revocation reason")}<input required name="reason" maxLength={220} className={field}/></label>
        <button className={primary} disabled={busy}>{t("Thu hồi xác minh","Revoke verification")}</button>
      </form>
    </details>}
    {error && <p role="alert" className="text-rose-800">{error}</p>}
  </div>;
}
