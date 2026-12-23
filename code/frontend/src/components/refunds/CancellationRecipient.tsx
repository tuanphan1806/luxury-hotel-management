"use client";

import { useId, useRef, useState } from "react";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import type { cancellationCheck, RecipientDraft } from "@/lib/cancellation-payee";
import type { PayoutInfo } from "./VerifyRecipient";

const field = "mt-1 block min-h-11 min-w-0 w-full rounded-lg border border-[#D8DDE1] bg-white px-3 text-[#0F2A43]";
const button = "min-h-11 py-2 text-left font-semibold underline disabled:opacity-50";
const time = (value?: string) => value && new Date(value).toLocaleString("vi-VN",{timeZone:"Asia/Ho_Chi_Minh"});

export function CancellationRecipient({item, check, change, manager, refresh, bank=false, readOnly=false, reviewed=false}: {
  item: PayoutInfo; check: ReturnType<typeof cancellationCheck>; change: (value: RecipientDraft | null) => void;
  manager: boolean; refresh: () => Promise<void>; bank?: boolean; readOnly?: boolean; reviewed?: boolean;
}) {
  const { localize:t } = useLanguage();
  const id = useId();
  const [error,setError] = useState("");
  const [busy,setBusy] = useState(false);
  const sending = useRef(false);
  const { data, payer, source, proxy, canEdit, verification, mismatch, existing, agreement } = check;
  const c = item.cancellationReceipt;
  if (!c) return null;
  const held = !!item.payoutStartedAt;
  const edit = canEdit && !readOnly;
  const update = (next: Partial<RecipientDraft>) => { setError(""); change({...data,...next}); };
  const methods = [
    ["ORIGINAL_RECEIPT",t("Đã đối chiếu biên nhận gốc","Original receipt checked")],
    ["BANK_RECORD",t("Đã đối chiếu sao kê bên nộp","Payer’s bank record checked")],
    ["DEPOSIT_REGISTER",t("Đã đối chiếu sổ thu cọc","Deposit register checked")],
  ];
  async function record(revoke: boolean) {
    if (sending.current || (!revoke && !verification)) return;
    sending.current = true; setBusy(true); setError("");
    try {
      await apiClient.post("/api/reservation-operations/refunds/"+item.refundId+"/verify-payout",revoke ? {
        version:item.refundVersion,paymentId:item.transactionId,amount:item.amount,revoke,
        channel:bank?"MANUAL_BANK_TRANSFER":"CASH_AT_COUNTER",reason:data.reason,
      } : verification);
      change(null);
      await refresh();
    } catch (e) {
      setError(getApiErrorMessage(e,t("Kiểm tra trạng thái trước khi tiếp tục.","Check status before proceeding.")));
    } finally { setBusy(false); sending.current=false; }
  }
  return <section className="min-w-0 space-y-2 break-words rounded-lg border border-[#D8DDE1] p-3 text-sm leading-6 text-[#0F2A43]" data-testid="cancellation-recipient">
    <p>{t("Chứng từ cọc","Deposit receipt")} · {c.reference || item.transactionId}</p>
    {c.paid && !c.deliveredTo && <p>{t("Phiếu cũ chưa ghi nhận danh tính khách thực nhận.","Legacy receipt with no recorded recipient.")}</p>}
    {(c.payer || proxy) && <p>{t("Người nộp tiền","Payer")} · <b>{payer}</b></p>}
    {c.roleUnconfirmed && <>
      <p role="status">{c.paid
        ? t("Phiếu cũ chưa phân biệt nhận thay và chuyển quyền.","The old receipt did not distinguish delegation from assignment.")
        : t("Cần đối chiếu thỏa thuận cũ để xác định quyền nhận.","Check the original agreement to determine entitlement.")}</p>
      {!c.paid && <p>{t("Người ghi trên thỏa thuận","Named in agreement")} · <b>{c.receiver}</b></p>}
    </>}
    {c.holder && (agreement || c.proxy || c.paid) && <p>{t("Người có quyền nhận","Entitled recipient")} · {c.holder}</p>}
    {c.mandate && (agreement || check.keepDelegate || c.paid || c.roleUnconfirmed) && <p>{t("Căn cứ","Authority")} · {c.mandate}</p>}
    {c.receiver && !c.paid && !c.roleUnconfirmed && (held || !edit || agreement) && (!c.proxy || check.keepDelegate) && <p>{c.proxy ? t("Người nhận thay","Delegate") : t("Người nhận tiền","Recipient")} · <b>{c.receiver}</b></p>}
    {c.paid && <>
      {c.deliveredTo && <p>{t("Người thực nhận","Paid to")} · <b>{c.deliveredTo}</b>{c.proxy && <> {t("(nhận thay)","(delegate)")}</>}</p>}
      {c.operator && <p>{bank ? t("Người mở lệnh QR","QR initiated by") : t("Người giao tiền","Paid by")} · #{c.operator} · {time(c.transferredAt)}</p>}
      <p>{c.drawer != null ? t("Quỹ ca","Drawer")+" #"+c.drawer : !bank && c.cashSource==="OFF_SHIFT" ? t("Quản lý ngoài ca","Manager outside shift") : ""}
        {c.result==="SEPAY_WEBHOOK" && (reviewed ? t("Quản lý xác minh giao dịch ngân hàng","Bank transfer verified by manager") : t("Ngân hàng báo nợ tự động","Automatic debit confirmation"))}</p>
    </>}
    {c.verifier && <p className="text-xs leading-5">{methods.find(row=>row[0]===c.method)?.[1]} · {t("Người xác minh","Verified by")} #{c.verifier} · {time(c.verifiedAt)} · {t("Phiên bản","Version")} {c.version}</p>}
    {!c.paid && !readOnly && <>
      {item.verificationRequired && <p role="status"><b>{t("Chờ xác minh người nhận","Recipient verification required")}</b><br/>
        {!c.linked ? t("Kiểm tra liên kết chứng từ với lần hủy.","Check the receipt and cancellation link.")
          : !manager ? t("Liên hệ quản lý đối chiếu chứng từ cọc và quyền nhận.","Ask a manager to check the receipt and entitlement.")
          : t("Đối chiếu đúng người nộp trên chứng từ gốc và quyền của người nhận. Chỉ trùng tên chưa đủ.","Check the original payer and recipient entitlement. Matching names alone are insufficient.")}</p>}
      {edit && !proxy && !c.payer && <label className="block">{t("Người nộp tiền","Payer")}
        <input autoComplete="off" className={field} maxLength={100} value={data.payer ?? ""} onChange={e=>update({payer:e.target.value})}/></label>}
      {edit && !proxy && !(c.payer && c.method) && <label className="block">{t("Căn cứ xác minh","Verification evidence")}
        <select className={field} value={data.basis ?? ""} onChange={e=>update({basis:e.target.value})}>
          <option value="">{t("Chọn chứng từ đã đối chiếu","Choose checked document")}</option>
          {methods.map(([value,label])=><option key={value} value={value}>{label}</option>)}
        </select></label>}
      {edit && c.roleUnconfirmed && <fieldset>
        <legend className="font-bold">{t("Quyền nhận theo thỏa thuận","Entitlement under the agreement")}</legend>
        <label className="flex min-h-11 items-center gap-2"><input type="radio" name={id} checked={data.legacyRole==="DELEGATE"}
          onChange={()=>update({legacyRole:"DELEGATE"})}/>{t("Nhận thay cho","Collecting for")} {payer}</label>
        <label className="flex min-h-11 items-center gap-2"><input type="radio" name={id} checked={data.legacyRole==="HOLDER"}
          onChange={()=>update({legacyRole:"HOLDER"})}/>{t("Đã chuyển quyền cho","Rights assigned to")} {c.receiver}</label>
      </fieldset>}
      {source && !held && !agreement && !c.roleUnconfirmed && (edit || existing) && <fieldset disabled={!edit}>
        <legend className="font-bold">{t("Người nhận tiền","Recipient")}</legend>
        <label className="flex min-h-11 items-center gap-2"><input type="radio" name={id} checked={!proxy}
          onChange={()=>update({proxy:false,receiver:undefined,mandate:undefined,transferRight:false})}/>{t("Chính người nộp","Original payer")}</label>
        <label className="flex min-h-11 items-center gap-2"><input type="radio" name={id} checked={proxy}
          onChange={()=>update({proxy:true})}/>{check.transferRight ? t("Người có quyền theo thỏa thuận","Entitled by agreement") : t("Người nhận thay","Delegate")}</label>
      </fieldset>}
      {edit && held && source && !c.roleUnconfirmed && <label className="block"><input type="checkbox" checked={proxy} onChange={e=>update({proxy:e.target.checked,transferRight:false})}/> {check.transferRight ? t("Người có quyền theo thỏa thuận","Entitled by agreement") : t("Người nhận thay","Delegate")}</label>}
      {edit && proxy && !c.roleUnconfirmed && <>
        <label className="block">{check.transferRight ? t("Họ tên người có quyền nhận","Entitled recipient name") : t("Họ tên người nhận thay","Delegate name")}
          <input autoComplete="off" className={field} readOnly={bank} maxLength={100} value={bank ? item.accountHolderName : data.receiver ?? (c.proxy ? c.receiver : "") ?? ""}
            onChange={e=>update({receiver:e.target.value,transferRight:false})}/></label>
        <label className="block">{check.transferRight ? t("Thỏa thuận chuyển quyền","Assignment agreement") : t("Căn cứ nhận thay","Authority reference")}
          <input autoComplete="off" className={field} maxLength={220} value={data.mandate ?? (check.keepDelegate ? c.mandate : "") ?? ""} onChange={e=>update({mandate:e.target.value,transferRight:false})}
            placeholder={t("Sổ ủy quyền 21/12 mục 3","Authority register 21/12 entry 3")}/></label>
        {check.agreementReference && <div className="text-sm">
          <p role="status">{check.transferRight
            ? t("Người có quyền nhận theo thỏa thuận","Entitled by agreement")+" · "+(bank ? item.accountHolderName : data.receiver || c.receiver)
            : t("Người có quyền nhận vẫn là","Entitlement remains with")+" "+payer}</p>
          <button type="button" className={button} aria-pressed={check.transferRight}
            onClick={()=>update({transferRight:!check.transferRight})}>
            {check.transferRight ? t("Chỉ nhận thay","Delegate only")
              : t("Thỏa thuận chuyển quyền cho người này","Agreement transfers entitlement to this person")}
          </button>
        </div>}
        <p className="text-xs leading-5">{t("Đối chiếu đúng người, khoản và thời hạn. Ghi ngày và mục trong sổ ủy quyền, sổ liên hệ qua kênh đã xác minh hoặc thỏa thuận. Nếu có thời hạn, thêm “đến 31/12/2026 18:00” (giờ Việt Nam).","Check the parties, amount and validity. Enter a dated entry in the authority register, verified contact register or agreement. For expiry, append “until 31/12/2026 18:00” (Vietnam time).")}</p>
      </>}
      {!check.validLimit && <p role="alert">{t("Thời hạn không hợp lệ hoặc đã hết hạn.","Invalid or expired authority.")}</p>}
      {mismatch && <p role="alert">{c.roleUnconfirmed
        ? t("Chủ tài khoản chưa khớp người ghi trên thỏa thuận. Hãy đối chiếu lại.","The account holder differs from the person in the agreement. Check the destination.")
        : agreement ? t("Tài khoản chưa khớp người có quyền theo thỏa thuận.","Destination does not match the agreement.") : t("Khác chủ tài khoản. Kiểm tra căn cứ nhận thay trước khi chuyển.","Account holder differs. Check the delegation before transferring.")}</p>}
      {edit && held && <><label className="block"><input type="checkbox" checked={!!data.stopped} onChange={e=>update({stopped:e.target.checked})}/> {t("Đã dừng giao, xác minh chưa chi và không còn lệnh đang chạy.","Stopped, verified unpaid and no active attempt.")}</label>
        <label className="block">{t("Căn cứ chưa giao","Evidence of non-payment")}<input className={field} maxLength={220} autoComplete="off" value={data.reason ?? ""} onChange={e=>update({reason:e.target.value})}/></label></>}
      {edit && (verification || held) && <button type="button" className={button} disabled={!verification || busy}
        onClick={()=>void record(false)}>{t("Lưu xác minh, chưa chi","Save verification without paying")}</button>}
      {manager && (existing || c.mandate) && (!bank || !held) && <details>
        <summary className="cursor-pointer py-2">{t("Thu hồi căn cứ trước chi","Revoke before payment")}</summary>
        <label>{t("Lý do thu hồi","Revocation reason")}<input className={field} maxLength={220} autoComplete="off" value={data.reason ?? ""} onChange={e=>update({reason:e.target.value})}/></label>
        <button type="button" className={button} disabled={busy || !data.reason?.trim()} onClick={()=>void record(true)}>{t("Thu hồi xác minh","Revoke verification")}</button>
      </details>}
      {!held && check.ready && <p>{t("Chỉ bắt đầu khi đã đối chiếu đúng người nhận.","Start only after checking the recipient.")}</p>}
    </>}
    {item.validUntil && <p>{t("Hiệu lực đến","Valid until")} · {time(item.validUntil)}</p>}
    {error && <p role="alert">{error}</p>}
  </section>;
}
