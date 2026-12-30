import type { PayoutInfo } from "@/components/refunds/VerifyRecipient";

export interface CancellationReceipt {
  linked: boolean; paid?: boolean; roleUnconfirmed?: boolean; reference?: string; decision?: number; version?: number;
  payer?: string; holder?: string; method?: string; receiver?: string; proxy?: boolean; mandate?: string;
  verifier?: number; verifiedAt?: string; deliveredTo?: string; operator?: number; transferredAt?: string;
  result?: string; drawer?: number; cashSource?: string;
}

export interface RecipientDraft {
  key: string; payer?: string; basis?: string; proxy?: boolean; receiver?: string; mandate?: string;
  stopped?: boolean; reason?: string; transferRight?: boolean; legacyRole?: "DELEGATE" | "HOLDER";
}

export function draftKey(item: PayoutInfo) { return item.refundId + "/" + item.refundVersion; }
const normalize = (s: string) => s.normalize("NFD").replace(/[\u0300-\u036f]/g,"").toUpperCase()
  .replace(/Đ/g,"D").replace(/\s+/g," ").trim();

// Names can reject a mismatched destination. The operator must check the source document separately.
export function cancellationCheck(item: PayoutInfo, draft: RecipientDraft | null, manager: boolean, bank = false) {
  const c = item.cancellationReceipt;
  const key = draftKey(item);
  const data: RecipientDraft = draft?.key === key ? draft : { key };
  const unconfirmed = !!c?.roleUnconfirmed;
  const existing = !!c?.receiver && !item.verificationRequired && !unconfirmed;
  const held = !!item.payoutStartedAt;
  const agreement = !!c?.mandate && !c.proxy && !unconfirmed;
  const canEdit = manager && c?.linked && !c.paid && !agreement && (!held || (!bank && !existing));
  const payer = (c?.payer || data.payer || "").trim();
  const basis = (c?.payer && c.method) || data.basis;
  const source = !!basis && payer.length >= 2;
  const keepDelegate = !!c?.proxy && (!bank || (!!c.receiver && !!item.accountHolderName &&
    normalize(c.receiver) === normalize(item.accountHolderName)));
  const proxy = !!(source && (unconfirmed || (canEdit ? data.proxy ?? keepDelegate : keepDelegate)));
  const receiver = (unconfirmed ? c.receiver : bank ? item.accountHolderName : proxy ? data.receiver ?? (c?.proxy ? c.receiver : "") : payer)?.trim();
  const raw = unconfirmed ? c.mandate : proxy || agreement ? (data.mandate ?? (agreement || keepDelegate ? c?.mandate : ""))?.trim() : undefined;
  const [mandate,until,extra] = raw?.split(/\s+(?:đến|until)\s+/iu) ?? [];
  const limit = until?.match(/^(\d{2})\/(\d{2})\/(\d{4}) (\d{2}):(\d{2})$/);
  const iso = limit && limit[3]+"-"+limit[2]+"-"+limit[1]+"T"+limit[4]+":"+limit[5]+":00";
  const expiry = iso ? Date.parse(iso+"+07:00") : NaN;
  const validLimit = until === undefined || (extra === undefined && !!iso && expiry > Date.now()
    && new Date(expiry+7*3600000).toISOString().startsWith(iso));
  const expires = validLimit && Number.isFinite(expiry) ? new Date(expiry).toISOString()
    : mandate && mandate === c?.mandate ? item.validUntil : undefined;
  const agreementReference = /^(Thỏa thuận|Agreement) /iu.test(mandate ?? "");
  const transferRight = unconfirmed ? data.legacyRole === "HOLDER" : agreement || (proxy && !!data.transferRight);
  const unchanged = existing && (agreement || (!transferRight && proxy === !!c.proxy && (!proxy ||
    (receiver === c.receiver && raw === c.mandate))));
  const named = !!receiver && receiver.length >= 2;
  const reference = /^(Sổ ủy quyền|Sổ liên hệ|Thỏa thuận|Authority register|Contact register|Agreement) \d{1,2}\/\d{1,2}(\/\d{4})? (mục|entry) [1-9]\d{0,5}$/iu;
  const expected = agreement ? c?.holder : payer;
  const mismatch = unconfirmed
    ? bank && (!item.accountHolderName || !receiver || normalize(item.accountHolderName) !== normalize(receiver))
    : !!(bank && source && named && !proxy && (!expected || normalize(expected) !== normalize(receiver)));
  const renewAgreement = bank && manager && agreement && c.linked && !c.paid && !held;
  const roleChecked = !unconfirmed || (agreementReference && (data.legacyRole === "HOLDER" || data.legacyRole === "DELEGATE"));
  const eligible = roleChecked && (canEdit || renewAgreement) && !unchanged && source && named && !mismatch && !!item.receiptPayerKey && validLimit &&
    (!transferRight || agreementReference) && (!proxy || reference.test(mandate ?? "")) && (!held || (data.stopped && (data.reason?.trim().length ?? 0) >= 5));
  const verification = eligible ? {
    version: item.refundVersion, paymentId: item.transactionId, amount: item.amount,
    channel: bank ? "MANUAL_BANK_TRANSFER" : "CASH_AT_COUNTER", payer, payerKey: item.receiptPayerKey,
    receiver: agreement ? c?.holder : receiver, receiverKey: unconfirmed ? "CONFIRM_" + data.legacyRole
      : transferRight ? "HOLDER"
      : proxy ? (agreementReference ? "DELEGATE" : "PROXY") : item.receiptPayerKey,
    verified: true, basis, mandate, expires,
    verifiedUnpaid: held, reason: held ? data.reason : undefined,
    account: bank ? { bankCode: item.bankCode, bankName: item.bankName, accountNumber: item.accountNumber,
      accountHolderName: item.accountHolderName } : undefined,
  } : undefined;
  return { data, payer, basis, proxy, source, canEdit, mismatch, validLimit, keepDelegate, existing, agreement, agreementReference, transferRight, verification,
    ready: !!(c?.linked && !c.paid && (unchanged || verification)) };
}
