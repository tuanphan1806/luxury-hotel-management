"use client";

import { useId, useRef, useState } from "react";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import { debitDecision, singleDebit, type Finding, type BankDebitReview } from "@/lib/debit-review";
import { formatVND } from "@/lib/checkout-reconciliation";

type Choice = "paid" | "unpaid" | "pending";
interface Ticket {
  refundId: string; refundVersion: number; reservationId: number; recipientId: string;
  recipientVersion: number; debitRevision?: number; amount: number; payoutStartedAt?: string;
  status: string; completionMethod?: string;
}
const control = "mt-1 min-h-11 w-full min-w-0 rounded-lg border border-[#AAB4BC] bg-white px-2 text-base";
const button = "min-h-11 rounded-lg bg-[#0F2A43] px-4 py-2 font-semibold text-white disabled:opacity-50";
const time = (s?:string) => s && new Date(s).toLocaleString("vi-VN",{ timeZone:"Asia/Ho_Chi_Minh" });

export function DebitReview({review, ticket, admin, receipt, refresh}: {
  review: BankDebitReview; ticket: Ticket; admin: boolean; receipt?: string | null;
  refresh: (error?: string) => Promise<void>;
}) {
  const {localize:t} = useLanguage();
  const group = useId();
  const [open,setOpen] = useState(false);
  const [choice,setChoice] = useState<Choice>();
  const [finding,setFinding] = useState<Finding|"">("");
  const [reference,setReference] = useState("");
  const [selected,setSelected] = useState(singleDebit(review.debits.filter(e=>!e.supportingNotice)));
  const [busy,setBusy] = useState(false);
  const saving = useRef(false);
  const toggle = useRef<HTMLButtonElement>(null);
  const {history,credits,unclassified,pendingAmount,unallocated,wrongDestination} = review;
  const debits = review.debits.filter(e=>!e.supportingNotice);
  const showReference = (reference?: string) => reference?.trim() || t("Chưa có mã tham chiếu","No reference yet");
  const event = debits.find(e=>e.id===selected);
  const wrong = event?.wrongDestination;
  const paid = ticket.status==="SUCCEEDED";
  const canMatch = event?.eligible && !credits.length && !wrong &&
    (!paid || ticket.completionMethod==="MANUAL_FALLBACK");
  const canReturn = !paid && event?.eligible && debits.length===1 && credits.length>0 &&
    credits.every(c=>c.eligible) && unallocated===0;
  const canReject = !paid && event?.eligible && debits.length===1 && !credits.length && !wrong;
  const command = debitDecision(event,finding,reference);
  const labels = {
    BANK_DELAY:t("Đã chuyển đúng người nhận","Recipient paid in full"),
    NOT_DEBITED:t("Ngân hàng xác nhận không trích tiền","No debit confirmed"),
    RETURNED:t("Đã đối chiếu đủ tiền về","Full return verified"),
    WRONG_DESTINATION:t("Chuyển nhầm người – chờ xử lý","Wrong recipient – follow-up required"),
    PENDING:t("Chưa đủ căn cứ xác nhận","Not enough evidence"),
    REOPEN:t("Đã mở lại khoản hoàn","Reopened for payment"),
  };
  const choices: [Choice,string,boolean][] = [
    ["paid",labels.BANK_DELAY,!!canMatch],
    ["unpaid",t("Đã xác minh giao dịch không thành công hoặc tiền đã hoàn về","Transfer failed or funds returned"),!!(canReturn||canReject)],
    ["pending",labels.PENDING,!!event],
  ];
  function reset() {
    setChoice(undefined); setFinding(""); setReference("");
  }
  async function save(reopen=false) {
    if (!admin || saving.current || (reopen ? !review.reopenAllowed : !command)) return;
    const scope = "debit:"+ticket.refundId+":"+review.snapshot+":"+(reopen?"resume":selected+finding);
    saving.current = true;
    setBusy(true);
    let failure: string | undefined;
    try {
      const url = "/api/reservation-operations/";
      const {refundId,refundVersion:version,recipientId,recipientVersion,debitRevision:revision} = ticket;
      const headers = {"Idempotency-Key":getOrCreateIdempotencyKey(scope)};
      if (reopen) {
        await apiClient.post(url+ticket.reservationId+"/refunds/"+refundId+"/resume",
          {version, reason:"Mở lại sau khi đối chiếu kết quả ngân hàng trên phiếu hoàn."},{headers});
      } else {
        await apiClient.post(url+"refunds/"+refundId+"/review-debit",
          {...command,version,revision,recipientId,recipientVersion,snapshot:review.snapshot},{headers});
      }
      clearIdempotencyKey(scope);
    } catch (err) {
      failure = getApiErrorMessage(err,t("Chưa nhận được kết quả.","No result received."))+" "+
        t("Kiểm tra trạng thái mới nhất và lịch sử trước khi tiếp tục.","Check the latest state and history before continuing.");
    }
    await refresh(failure);
  }
  return <section aria-label={t("Đối soát ngân hàng","Bank review")} className={"mt-3 min-w-0 space-y-2 rounded-xl border p-3 text-sm leading-6 text-[#0F2A43] [overflow-wrap:anywhere] "+
    (unclassified ? "border-amber-300 bg-amber-50" : "border-slate-200 bg-slate-50")}>
    {unclassified && <>
      <h3 className="font-bold">{t("Cần đối soát giao dịch ngân hàng","Bank transfer needs review")}</h3>
      {wrongDestination && <p className="font-bold text-rose-800">{labels.WRONG_DESTINATION}</p>}
      {review.debits.map(e=><p key={e.id}>{e.awaitingEvidence
        ? t("Thông báo chưa xác minh, chưa tính vào chênh lệch","Unverified notice, excluded from difference")
        : t("Ngân hàng đã báo tiền ra","Bank reported a debit of")} <b>{e.amount==null?"—":formatVND(e.amount)}</b> · {showReference(e.reference)}
        {e.supportingNotice && <> · {t("Đối chiếu cả thông báo này với kết quả ngân hàng của cùng lần chuyển.","Check this notice against the same transfer’s bank result.")}</>}
        {e.amount!==ticket.amount && <> · {t("Số phải hoàn","Expected refund")} {formatVND(ticket.amount)}</>}
      </p>)}
      {credits.map(c=><p key={c.id}>{t("Báo có cần đối chiếu","Credit to check")} · {formatVND(c.amount)} · {showReference(c.reference)}</p>)}
      <p role="status">{paid ? t("Đã ghi hoàn. Kiểm tra khoản phát sinh riêng.","Refund already posted. Check the separate movement.") :
        t("Chưa xác nhận khách đã nhận tiền.","Payment to the customer is unconfirmed.")}{" "}
        {t("Không chuyển thêm khi chưa đối soát.","Do not pay again before review.")}</p>
      <p>{t("Chênh lệch ngân hàng cần làm rõ","Bank difference to explain")} · <b>{formatVND(unallocated)}</b></p>
      <details>
        <summary className="cursor-pointer py-2 font-semibold underline">{t("Chi tiết giao dịch","Transaction details")}</summary>
        {review.holder && <p>{t("Người có quyền khi mở lệnh","Entitled at initiation")} · {review.holder}</p>}
        {review.receiver && <p>{t("Người dự kiến nhận","Intended recipient")} · {review.receiver}</p>}
        {review.mandate && <p>{t("Căn cứ nhận tiền","Authority")} · {review.mandate}</p>}
        {review.reported && <p>{t("Báo chưa rõ kết quả","Uncertain outcome reported")} · {time(review.reported)}</p>}
        {ticket.payoutStartedAt && <p>{t("Bắt đầu chuyển","Started")} · {time(ticket.payoutStartedAt)}</p>}
        {[...review.debits,...credits].map(e=><p key={e.id} className="border-t py-1">
          {showReference(e.reference)} · {e.legacy?t("Giao dịch cũ, kiểm tra đúng lần chuyển","Legacy record, verify the original attempt"):!e.attempt||e.attempt==="NO_REVISION"?t("Chưa xác định phiên bản","Version unclear"):e.attempt}
          <br/>{t("Phát sinh","Occurred")} · {time(e.occurred)}<br/>{t("Nhận tin","Received")} · {time(e.received)} (GMT+7)
        </p>)}
      </details>
      {!admin && <p>{t("Liên hệ quản lý để đối soát.","Contact a manager for review.")}</p>}
    </>}
    {history.length>0 && <>
      <p className="font-semibold">{t("Lần xử lý gần nhất","Last action")} · {labels[history[history.length-1].finding]}</p>
      <details><summary className="cursor-pointer py-2 font-semibold underline">{t("Lịch sử đối soát","Review history")} ({history.length})</summary>
        <ol>{history.map((h,i)=><li className="border-t py-2" key={i}>
          <b>{labels[h.finding]}</b> · {formatVND(h.amount)} · {h.reference}
          {h.operator && <p>{t("Mở lệnh","Started by")} #{h.operator} · {time(h.started)} · TK{h.revision}</p>}
          {h.occurred && <p>{t("Giờ ngân hàng","Bank time")} · {time(h.occurred)}</p>}
          <p>{t("Quản lý","Manager")} #{h.reviewer} · {time(h.at)} (GMT+7)</p>
          {h.evidence && <p>{t("Căn cứ","Evidence")} · {h.evidence}</p>}
        </li>)}</ol>
      </details>
    </>}
    <p>{t("Còn phải hoàn","Still owed")} · <b>{formatVND(pendingAmount)}</b></p>
    {receipt && !paid && <a target="_blank" rel="noreferrer" className="inline-block py-2 font-semibold underline" href={receipt}>{t("Xem biên lai","View receipt")}</a>}
    {review.reopenAllowed && <>
      <p>{t("Khách chưa nhận tiền. Mở lại để kiểm tra trước khi chuyển. Thao tác này chưa gửi lệnh.","The customer is unpaid. Reopen to recheck. This does not send a transfer.")}</p>
      {admin ? <button type="button" className={button} disabled={busy} onClick={()=>void save(true)}>{t("Mở lại khoản hoàn","Reopen refund")}</button> :
        <p>{t("Liên hệ quản lý để mở lại.","Ask a manager to reopen.")}</p>}
    </>}
    {unclassified && admin && debits.length>0 && <>
      <button type="button" ref={toggle} className="block min-h-11 font-semibold underline" aria-expanded={open} aria-controls={group}
        disabled={busy} onClick={()=>{reset(); setOpen(!open);}}>{t("Đối soát giao dịch","Review transfer")}</button>
      <fieldset hidden={!open} disabled={busy} id={group} className="min-w-0 space-y-2"
        onKeyDown={e=>{if(e.key==="Enter" && e.target instanceof HTMLInputElement)e.preventDefault();}}>
        {debits.length>1 && <label className="block">{t("Giao dịch đã xác định","Identified transfer")}
          <select className={control} value={selected} onChange={e=>{reset(); setSelected(e.target.value);}}>
            <option value="">{t("Chọn giao dịch","Select a transfer")}</option>
            {debits.map(e=><option value={e.id} key={e.id}>{showReference(e.reference)} · {time(e.occurred)} · {formatVND(e.amount)}</option>)}
          </select></label>}
        {event && !event.eligible && <p>{t("Chưa khớp lần chuyển, số tiền hoặc chứng từ gốc. Giữ chờ.","Attempt, amount or original record not matched. Keep on hold.")}</p>}
        {choices.map(([key,label,allowed])=><label key={key} className="flex min-h-11 items-start gap-2 rounded-lg bg-white p-2 has-[:disabled]:text-slate-500">
          <input type="radio" name={group} checked={choice===key} disabled={!allowed} className="mt-1 size-4 shrink-0" onChange={()=>{
            reset(); setChoice(key); if(key==="pending") setFinding("PENDING");
          }}/>{label}</label>)}
        {choice && <div className="space-y-2">
          <h4 className="font-semibold">{t("Căn cứ đối soát","Review evidence")}</h4>
          {choice==="paid" && <p>{t("Chỉ ghi nhận lần chuyển cũ. Đối chiếu đích thực nhận trên kết quả ngân hàng độc lập, kể cả khi báo nợ đến muộn hoặc thiếu đích.","Record only the original transfer. Verify the actual destination independently, including late or incomplete notices.")}</p>}
          {choice==="unpaid" && <p>{t("Khách chưa nhận, không còn lệnh có thể chi muộn. Lưu vẫn giữ nghĩa vụ, chưa mở lại.","No payment received and no late execution possible. Saving leaves the debt open and does not reopen the transfer.")}</p>}
          {choice==="pending" && <p>{t("Chỉ lưu tiến độ. Vẫn khóa chi.","Save progress only. Further payment stays blocked.")}</p>}
          <label className="block">{t("Kết quả đã kiểm tra","Verified result")}
            <select className={control+" text-sm"} value={finding} onChange={e=>{setFinding(e.target.value as Finding); setReference("");}}>
              {choice!=="pending" && <option value="">{t("Chọn kết quả ngân hàng","Select bank finding")}</option>}
              {choice==="paid" && <option value="BANK_DELAY">{t("Đúng đích, đủ tiền","Paid in full to recipient")}</option>}
              {choice==="unpaid" && canReject && <option value="NOT_DEBITED">{t("Từ chối, không trích","Rejected, no debit")}</option>}
              {choice==="unpaid" && canReturn && <option value="RETURNED">{t("Đã về đủ tiền","Returned in full")}</option>}
              {choice==="pending" && <option value="PENDING">{t("Đang xác minh","Awaiting verification")}</option>}
              {choice==="pending" && event?.eligible && !paid && <option value="WRONG_DESTINATION">{t("Đã xác minh sai đích","Wrong recipient")}</option>}
            </select>
          </label>
          {finding==="BANK_DELAY" && <p>{t("Ngân hàng ghi nhận muộn. Đã kiểm tra đúng lần chi, số tiền, tài khoản đích thực tế và người có quyền tại lúc chuyển.","Late bank posting. Original transfer, amount, actual destination and recipient authority checked.")}</p>}
          <label className="block">{finding==="PENDING"?t("Thông tin đã thu thập","Progress note"):t("Mã kết quả tra soát","Final bank result reference")}
            <input value={reference} className={control} maxLength={finding==="PENDING"?160:80} autoComplete="off"
              onChange={e=>setReference(e.target.value)}/>
          </label>
          <p className="text-xs">{finding==="PENDING"?t("Tối thiểu 5 ký tự.","At least 5 characters."):t("Dùng mã kết quả có chữ và số, từ 6 ký tự. Mã gửi yêu cầu chưa đủ.","Use a final reference with letters and numbers, at least 6 characters. A request code is insufficient.")}{" "}
            {t("Không nhập số tài khoản hay dữ liệu cá nhân.","Omit account numbers and personal details.")}</p>
        </div>}
        <div className="flex flex-wrap gap-2">
          <button type="button" className={button} disabled={!command} onClick={()=>void save()}>{t("Lưu kết quả","Save result")}</button>
          <button type="button" className="min-h-11 px-4 font-semibold" onClick={()=>{reset();setOpen(false);toggle.current?.focus();}}>{t("Đóng","Close")}</button>
        </div>
      </fieldset>
    </>}
  </section>;
}
