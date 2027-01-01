"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { formatVND } from "@/lib/checkout-reconciliation";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { CancellationRecipient } from "./CancellationRecipient";
import { cancellationCheck, type RecipientDraft } from "@/lib/cancellation-payee";
import { primary, VerifyRecipient, type PayoutInfo } from "./VerifyRecipient";
import { activeInstruction, canStartFromQueue, sameReview } from "@/lib/cash-instruction";

export interface CashInfo extends PayoutInfo {
  cancellationRefund?: boolean; cashSource?: string; cashDrawer?: number; proposedDrawer?: number; mayRecalculate?: boolean; canChangeSource?: boolean; cashClaimedBy?: string; cashReleaseAllowed?: boolean;
  originalPayerName?: string; originalPayerId?: number; transactionReference?: string; refundCode?: string;
  refundDetail?: { role?: string; recipientName?: string; recipientId?: number };
  reservationCode?: string; status: string; availableCash?: number; cashAfter?: number;
  sourceChoice?: boolean; mine?: boolean; mayRecord?: boolean; reportedCash?: boolean;
  screenOwner?: boolean; mayHandOver?: boolean; cashBlock?: string; payoutReconciliationRequired?: boolean;
}

// In-memory for the life of this document. A duplicated tab never inherits a permit.
let nonce: string | undefined;
function pageKey() { return nonce ??= crypto.randomUUID(); }
const secondary = "min-h-11 rounded-lg border border-[#D8DDE1] px-3 text-sm font-bold text-[#0F2A43]";
export default function CashHandover({ initial, operator, admin, dismiss, update, cancelFlow, pointerGuard }: {
  pointerGuard?: { current: number };
  initial: CashInfo; operator: string; admin: boolean; dismiss: () => void;
  update: (done: boolean, withdrawn?:boolean) => Promise<void>; cancelFlow: boolean;
}) {
  const { localize: t } = useLanguage();
  const [item, setItem] = useState(initial);
  const [draft,setDraft] = useState<RecipientDraft | null>(null);
  const check = cancellationCheck(item,draft,admin);
  const [source, choose] = useState("");
  const [switching, switchSource] = useState(false);
  const [reason, setReason] = useState("");
  const [stopped, setStopped] = useState(false);
  const [error, setError] = useState("");
  const [pause, setPause] = useState(true);
  const [loaded, setLoaded] = useState(false);
  const [busy, setBusy] = useState(false);
  const [recordOnly, setRecordOnly] = useState(false);
  const [review, setReview] = useState(false);
  const [reconciling, reconcile] = useState(false);
  const sequence = useRef(0);
  const sending = useRef(false);
  const deadline = useRef(0);
  const last = useRef(initial);
  const path = "/api/reservation-operations/refunds/" + initial.refundId;
  const command = useCallback(async (action: string, row: CashInfo, fields: object = {}) => {
    const start = performance.now();
    const order = ++sequence.current;
    const result = await apiClient.post<CashInfo>(path + "/" + action, {
      screen: pageKey(), version: row.refundVersion, ...fields,
    }, { headers: { "X-Desk-Operator": operator } });
    const next = result.data;
    if (sequence.current !== order || next.refundId !== row.refundId || next.amount !== row.amount) return;
    const end = next.screenOwner && next.validUntil ? Date.parse(next.validUntil) - Date.now() : Infinity;
    deadline.current = Math.min(start + 2700, performance.now() + end);
    if (!sameReview(last.current, next)) {
      setDraft(null);
      choose(""); setReason(""); setStopped(false); switchSource(false); reconcile(false);
      if (action === "cash-status" && last.current.payoutStartedAt) setReview(true);
    }
    last.current = next;
    setLoaded(true);
    setItem(next);
    setPause(document.hidden || !navigator.onLine || performance.now() >= deadline.current);
    return next;
  }, [operator, path]);

  const inspect = useCallback(async () => {
    if (sending.current) return;
    try {
      const next = await command("cash-status", last.current);
      if (next) setError("");
      return next;
    } catch (e) {
      setPause(true); setReview(true);
      setError(getApiErrorMessage(e, t("Chưa rõ kết quả. Không giao thêm tiền.", "Unknown result. Do not pay again.")));
    }
  }, [command,t]);
  useEffect(() => {
    const invalidate = () => { ++sequence.current; };
    const hide = () => {
      invalidate(); deadline.current = 0; setPause(true);
      if (last.current.payoutStartedAt || sending.current) setReview(true);
    };
    const resume = () => { hide(); if (!document.hidden && navigator.onLine) void inspect(); };
    const timer = window.setInterval(() => {
      if (last.current.screenOwner && performance.now() >= deadline.current) { setPause(true); setReview(true); }
    }, 150);
    const poll = window.setInterval(() => {
      if (!document.hidden && navigator.onLine && !sending.current && last.current.payoutStartedAt
          && last.current.status === "REQUESTED") void inspect();
    }, 1050);
    window.addEventListener("offline", hide);
    window.addEventListener("online", resume);
    window.addEventListener("pagehide", hide);
    window.addEventListener("pageshow", resume);
    document.addEventListener("visibilitychange", resume);
    return () => {
      invalidate();
      window.clearInterval(timer); window.clearInterval(poll);
      window.removeEventListener("offline", hide); window.removeEventListener("online", resume);
      window.removeEventListener("pagehide", hide); window.removeEventListener("pageshow", resume);
      document.removeEventListener("visibilitychange", resume);
    };
  }, [inspect]);

  const held = Boolean(item.payoutStartedAt);
  const takeover = held && !item.mine && admin && item.cashReleaseAllowed;
  const rotate = held && item.mine && !item.screenOwner;
  const needsStop = takeover || rotate || switching;
  const done = item.status === "SUCCEEDED";
  const missing = item.availableCash != null && item.availableCash < item.amount;
  const go = !switching && !reconciling && !pause && !busy && !review && !recordOnly && activeInstruction(item);
  const receiver = item.verifiedReceiver || item.refundDetail?.recipientName || item.originalPayerName;
  const execute = async (transfer = false, reviewed = item) => {
    if (sending.current || document.hidden || !navigator.onLine) return;
    // A second pointer click can land on the backdrop or "delivered" after the form collapses.
    if (reviewed.cancellationReceipt && pointerGuard) pointerGuard.current = performance.now() + 600;
    sending.current = true;
    setBusy(true); setError(""); setPause(true);
    try {
      const current = last.current;
      if (!sameReview(current,reviewed)) {
        setReview(true);
        setError(t("Phiếu hoặc ca đã đổi. Vui lòng kiểm tra lại.","Review the changed refund or shift."));
        return;
      }
      const response = await command(transfer ? "release-cash" : "begin-cash", current, {
        verification: !current.payoutStartedAt && !transfer ? check.verification : undefined,
        source: source || undefined, expectedDrawer: source==="OFF_SHIFT" ? undefined :
          current.mine && !switching ? current.cashDrawer : current.proposedDrawer, confirmedUnpaid: stopped, reason: reason || undefined,
      });
      if (!response) { setReview(true); return; }
      setStopped(false); setReason(""); choose("");
      await update(false);
    } catch (e) {
      setReview(true);
      setError(getApiErrorMessage(e, t("Chưa xác định quyền giao. Hãy kiểm tra trạng thái.", "Check the current status.")));
    } finally { sending.current = false; setBusy(false); }
  };

  const launched = useRef(false);
  useEffect(() => {
    let cancelled = false;
    void inspect().then(row => {
      if (cancelled || launched.current || !row) return;
      launched.current = true;
      // Only an explicit action from the queue can claim. Never on reload or inspection.
      if (!row.cancellationReceipt && canStartFromQueue(!!cancelFlow, row) && !initial.payoutStartedAt && !row.payoutStartedAt && !row.sourceChoice
          && !row.verificationRequired && !row.cashBlock && row.status === "REQUESTED"
          && initial.refundVersion === row.refundVersion) void execute(false,row);
      else if (row.payoutStartedAt && row.mine) setReview(true);
    });
    return () => { cancelled = true; };
    // Initial intent must never replay on state changes.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  async function finish() {
    if (sending.current || !item.mayRecord || !item.screenOwner || pause || document.hidden
        || !navigator.onLine || performance.now() >= deadline.current) return;
    sending.current = true;
    setRecordOnly(true); setBusy(true); setPause(true);
    const key = "refund:" + operator + ":" + item.refundId + ":CASH_COMPLETE:" + item.refundVersion;
    try {
      const response = await apiClient.patch<CashInfo>("/api/payments/refund/" + item.refundId + "/cash-complete",
        { version: item.refundVersion, confirmed: true, screen: pageKey() },
        { headers: { "Idempotency-Key": getOrCreateIdempotencyKey(key), "X-Desk-Operator": operator } });
      if (response.data.refundId !== item.refundId || response.data.status !== "SUCCEEDED") throw Error();
      clearIdempotencyKey(key);
      last.current = response.data; setItem(response.data);
      await update(true);
      dismiss();
    } catch (e) {
      setReview(true);
      setError(getApiErrorMessage(e,t("Chưa rõ kết quả. Không giao lại.","Check the result. Do not pay again.")));
    } finally { sending.current = false; setBusy(false); }
  }
  async function reviewCash(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (sending.current || !navigator.onLine) return;
    const form = new FormData(event.currentTarget);
    const action = String(form.get("action"));
    const at = String(form.get("deliveredAt") || "");
    if (action === "RECORD" && !at) {
      setError(t("Cần giờ giao thực tế theo chứng từ.", "Enter the actual delivery time.")); return;
    }
    sending.current = true; setPause(true); setReview(true); setBusy(true);
    try {
      const row = await command("review-cash", item, {
        action, evidence: form.get("evidence"), verified: form.has("verified"),
        deliveredAt: action === "RECORD" ? new Date(at).toISOString() : undefined,
      });
      if (!row) return;
      const finished = row.status === "SUCCEEDED" || row.status === "CANCELLED";
      setError(""); reconcile(false); setStopped(false); setReason("");
      setRecordOnly(false);
      await update(finished, row.status==="CANCELLED");
      if (finished) dismiss();
    } catch (e) {
      setError(getApiErrorMessage(e,t("Đối chiếu lại kết quả cũ. Không giao lại.","Check the prior result. Do not pay again.")));
    } finally { sending.current = false; setBusy(false); }
  }
  const heading = useRef<HTMLHeadingElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  useEffect(()=>{
    if (go && document.activeElement === document.body) heading.current?.focus({preventScroll:true});
  }, [go]);
  const sourceLabel = item.cashSource==="OFF_SHIFT" ? t("Quản lý chi ngoài ca","Manager outside shift")
      : item.cashSource==="DRAWER" ? t("Quỹ ca","Cashier shift") + " #" + item.cashDrawer : "";
  return <div className="space-y-3 break-words p-5 text-sm leading-6 text-[#0F2A43]"
    onClickCapture={event=>{
      // Dismissing keeps the claim. Guard every payout action during the transition.
      if (item.cancellationReceipt && event.detail > 0 && pointerGuard && performance.now() < pointerGuard.current
          && !closeButton.current?.contains(event.target as Node)) {
        event.preventDefault();
        event.stopPropagation();
      }
    }}>
    <h2 ref={heading} id="dashboard-confirm-title" tabIndex={-1} data-modal-autofocus className="text-xl font-bold">{t("Hoàn tiền mặt","Cash refund")}</h2>
    <p id="dashboard-confirm-description">{item.reservationCode} · {item.refundCode} · {item.transactionReference}</p>
    <p className="text-lg font-bold tabular-nums">{formatVND(item.amount)}</p>
    {!item.cancellationReceipt && receiver && !item.verificationRequired && <p className="font-bold">{item.originalPayerName && !item.verifiedReceiver && !item.refundDetail?.recipientId ? t("Người nộp gốc và người nhận","Original payer and recipient") : t("Người nhận","Recipient")} · {receiver} {(item.refundDetail?.recipientId || item.originalPayerId) && !item.verifiedReceiver ? "#" + (item.refundDetail?.recipientId || item.originalPayerId) : ""}</p>}
    {!done && !item.cancellationReceipt && item.cancellationRefund && !receiver && !item.verificationRequired &&
      <p>{t("Đối chiếu người nhận theo chứng từ gốc của khoản hủy. Nếu chưa xác minh được, không giao tiền.",
        "Check the recipient against the original cancellation receipt. Do not pay if unverified.")}</p>}
    {item.refundDetail?.role==="FINAL_SETTLER" && <p>{t("Người quyết toán cuối cùng","Final settler")} · {item.refundDetail.recipientName}
      <br/>{t("Người nộp gốc","Original payer")} · {item.originalPayerName || item.receiptPayer}</p>}
    {held && <p>{t("Người phụ trách","Assigned to")} · {item.cashClaimedBy} · {new Date(item.payoutStartedAt!).toLocaleString("vi-VN",{timeZone:"Asia/Ho_Chi_Minh"})}</p>}
    {sourceLabel && <p>{t("Nguồn chi","Source")} · {sourceLabel}</p>}
    {item.cashSource==="OFF_SHIFT" && <p>{t("Không ảnh hưởng quỹ lễ tân.","Does not affect front desk cash.")}</p>}
    {item.availableCash!=null && <div className="rounded-lg bg-[#F1F0EA] p-3 tabular-nums">
      <p>{t("Quỹ khả dụng","Available cash")} · {formatVND(item.availableCash)}</p>
      {item.cashAfter!=null && <p>{t("Khả dụng sau hoàn","After refund")} · {formatVND(item.cashAfter)}</p>}
    </div>}
    {loaded && item.cancellationReceipt && <CancellationRecipient key={`cancel-${item.refundId}-${item.refundVersion}`} item={item} check={check} change={setDraft}
      manager={admin} readOnly={item.reportedCash || reconciling || busy || item.status!=="REQUESTED"}
      refresh={async()=>{setReview(false); await inspect(); await update(false);}}/>}
    {!item.cancellationReceipt && !done && loaded && !item.reportedCash && !reconciling && <VerifyRecipient key={`verify-${item.refundId}-${item.refundVersion}`} item={item} manager={admin}
      refresh={async()=>{setReview(false); await inspect();await update(false);}}/>}
    {done && error && <p role="alert">{error}</p>}
    {done ? <p role="status">{t("Đã hoàn tất. Không giao lại.","Already recorded. Do not pay again.")}</p> : <>
      {go && <p role="status" className="rounded-lg bg-emerald-50 p-3 font-bold text-emerald-900">{t("Được phép giao tiền. Chỉ xác nhận khi khách đã nhận đủ.","Handover authorized. Confirm after delivery.")}</p>}
      {!go && (!item.cancellationReceipt || !!item.cashBlock || held || pause) && <p role="status" className="rounded-lg bg-amber-50 p-3 text-amber-950">
        {item.cashBlock || (review || recordOnly || pause ? t("Kiểm tra trạng thái. Không giao thêm tiền.","Check status. Do not pay again.") : t("Kiểm tra người nhận trước khi tiếp tục.","Check recipient before proceeding."))}
      </p>}
      {held && item.mine && <p>{t("Đóng phiếu vẫn giữ trách nhiệm xử lý.","Closing this window keeps your assignment.")}</p>}
      {error && <p role="alert" className="text-rose-800">{error}</p>}
      {loaded && held && item.mine && item.canChangeSource && !item.verificationRequired && !item.payoutReconciliationRequired
        && !item.mayRecalculate && !reconciling && !recordOnly && <button type="button" disabled={busy} className={secondary}
          onClick={()=>{
            setReview(true); setReason(""); setStopped(false);
            choose(switching ? "" : item.cashSource==="DRAWER" ? "OFF_SHIFT" : "DRAWER");
            switchSource(!switching);
          }}>{switching ? t("Giữ nguồn hiện tại","Keep source")
            : item.cashSource==="DRAWER" ? t("Đổi sang chi ngoài ca","Switch to outside shift")
            : t("Đổi sang ca của tôi","Switch to my drawer") + " #" + item.proposedDrawer}</button>}
      {loaded && item.sourceChoice && <label className="block">{t("Chọn nguồn chi","Select payment source")}
        <select className={secondary+" w-full bg-white"} value={source} onChange={e=>choose(e.target.value)}>
          <option value="">{t("Chọn nguồn thực chi","Choose source")}</option>
          <option value="OFF_SHIFT">{t("Quản lý chi ngoài ca","Outside shift")}</option>
          <option value="DRAWER">{t("Ca của tôi","My own drawer")}</option>
        </select></label>}
      {loaded && needsStop && !reconciling && !item.mayRecalculate && !item.verificationRequired && !item.reportedCash && !item.payoutReconciliationRequired &&
        <div className="space-y-2 rounded-lg border p-3">
          <label>{t("Căn cứ đã dừng và chưa giao tiền","Evidence of stopped, unpaid handover")}
            <textarea className="min-h-16 w-full rounded-lg border" maxLength={500} value={reason} onChange={e=>setReason(e.target.value)}/></label>
          <label><input type="checkbox" checked={stopped} onChange={e=>setStopped(e.target.checked)}/> {t("Đã dừng ở nơi cũ, kiểm quỹ, xác minh chưa giao và không còn lệnh đang chi.","Previous screen stopped. Verified no cash or pending attempt.")}</label>
        </div>}
    </>}
    {loaded && held && !done && !switching && (item.mine || admin) && <details key={`review-${item.refundId}-${item.refundVersion}`} open={reconciling}
      className="rounded-lg border px-3" onToggle={event=>{
        reconcile(event.currentTarget.open);
        if (event.currentTarget.open) setReview(true);
      }}>
      <summary className="cursor-pointer py-2 font-bold">{t("Đối soát lần giao trước","Review prior delivery")}</summary>
      <p>{t("Không giao thêm tiền. Kiểm tra người nhận, thời điểm giao và quỹ thực chi.","Do not pay again. Check the recipient, delivery time and drawer.")}</p>
      {reconciling && <form className="grid gap-2 pb-3" onSubmit={e=>void reviewCash(e)}>
        <label>{t("Kết quả cần ghi","Result")}
          <select className={secondary+" w-full bg-white"} name="action" required defaultValue="">
            <option value="">{t("Chọn kết quả","Select result")}</option>
            {!item.reportedCash && <option value="REPORT">{t("Dừng giao và báo cần đối soát","Stop and report for review")}</option>}
            {item.reportedCash && item.mine && <option value="RECORD">{t("Ghi nhận đã giao trước đó","Record past delivery")}</option>}
            {item.reportedCash && admin && <option value="UNPAID">{t("Xác minh chưa giao, giữ người phụ trách","Verified unpaid, keep assignment")}</option>}
            {item.mayRecalculate && admin && <option value="REPRICE">{t("Chưa giao, rút phiếu để tính lại phí","Unpaid, withdraw outdated quote")}</option>}
          </select>
        </label>
        {item.reportedCash && item.mine && <label>{t("Nếu đã giao, giờ giao trên chứng từ (giờ thiết bị)","Delivery time on receipt, device time")}
          <input name="deliveredAt" type="datetime-local" step="1" className={secondary+" w-full"}/></label>}
        <label>{t("Căn cứ đối soát","Supporting evidence")}
          <textarea name="evidence" className="min-h-14 w-full rounded border" minLength={5} maxLength={255} required/></label>
        <label><input type="checkbox" name="verified" required/> {t("Đã dừng giao và đối chiếu đúng kết quả đã chọn.","Handovers stopped, selected result verified.")}</label>
        <button disabled={busy} className={primary}>{t("Ghi kết quả đối soát","Save review")}</button>
      </form>}
    </details>}
    <footer className="flex flex-wrap justify-end gap-2 border-t pt-3">
      <button ref={closeButton} className={secondary} disabled={busy} onClick={dismiss}>{t("Đóng","Close")}</button>
      {done && error && <button className={secondary} disabled={busy}
        onClick={()=>void inspect()}>{t("Tải lại hồ sơ","Reload record")}</button>}
      {!done && <>
        {(held || pause || error || missing || review) && !go && <button className={secondary} disabled={busy}
          onClick={()=>void inspect()}>{t("Kiểm tra trạng thái","Check status")}</button>}
        {loaded && !item.mayRecalculate && !reconciling && !pause && !busy && !missing && !item.reportedCash &&
          (!item.verificationRequired || (item.cancellationReceipt && !held && admin && item.status==="REQUESTED")) &&
          !item.payoutReconciliationRequired && !recordOnly && ((!held && (!item.cashBlock || item.sourceChoice)) || needsStop) &&
          <button className={primary} disabled={Boolean((item.cancellationReceipt && !held && !check.ready) || (item.sourceChoice && !source) || (needsStop && (!stopped || reason.trim().length<5)))}
            onClick={()=>{setReview(false);void execute(Boolean(takeover));}}>
            {switching ? t("Xác nhận đổi nguồn","Confirm source change") : takeover ? t("Tiếp nhận và hoàn tiền","Take over") : rotate ? t("Tiếp tục tại đây","Continue here") : (cancelFlow || item.cancellationRefund) ? t("Bắt đầu giao tiền","Start cash handover") : t("Hoàn tiền mặt","Refund in cash")}
          </button>}
        {review && !switching && !reconciling && !recordOnly && item.screenOwner && item.mayHandOver && !pause && <button className={secondary}
          onClick={()=>setReview(false)}>{t("Đã kiểm tra chưa giao, tiếp tục","Verified unpaid, resume")}</button>}
        {!pause && !switching && !reconciling && item.mayRecord && item.screenOwner && <button className={primary} disabled={busy}
          onClick={()=>void finish()}>{t("Xác nhận đã giao tiền","Confirm cash delivery")}</button>}
      </>}
    </footer>
  </div>;
}
