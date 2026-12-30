"use client";

import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { useRouter } from "next/navigation";
import { useLanguage } from "@/components/i18n/LanguageProvider";
import { apiClient, getApiErrorMessage } from "@/lib/api";
import { browserSession } from "@/lib/browser-storage";
import { formatVND as money } from "@/lib/checkout-reconciliation";
import { clearIdempotencyKey, getOrCreateIdempotencyKey } from "@/lib/idempotency";
import CheckoutTenderActions from "./CheckoutTenderActions";
import CheckoutTenderDialog, { type Tender } from "./CheckoutTenderDialog";

type Person = { id: number; name: string };
type Units = { orderId: number; quantity: number };
type Line = {
  slotId: number; name: string; status: "OPEN" | "GROUP" | "SEPARATE"; guests: Person[];
  cost: number; paid: number; reserved: number; maximum: number; due: number; surplus: number;
  service: number; services: Units[]; fee: number; blocked: boolean; handedOverAt?: string;
  revision: string; refundable: Record<string,number>;
};
type Source = {
  paymentId: string; reference: string; label: string; method: string; status: string;
  slotId?: number; payerId?: number; originalRoom?: string; received: number; accepted: number;
  refunded: number; transferred: number; available: number; unmatched: number;
  temporary: number; expected: number; time?: string; shiftId?: number; operatorId?: number;
};
type View = {
  operator: string; revision: string; shiftId: number; rooms: Line[]; sources: Source[];
  claims: { id: string; paymentId: string; verifiedReceiver?: string; payerName?: string; cashSource?: string; payerId?: number; recipientId?: number; recipientName?: string; slotId?: number; amount: number; status: string; channel: string }[];
  settlerSources?: string[]; finalSettler?: Person; disputed?: boolean; unresolvedTransfer?: boolean;
  total: number; gross: number; net: number; refunded: number; due: number; surplus: number;
  difference: number; commonCost: number; applicable: number; issued: number;
  groupSurplus: number; free: number; held: number; shared: number; waiting: number; capacityUsed?: number; remainingFee: number;
  services: {id: number; name: string; quantity: number}[];
  blocked: boolean; legacy: boolean; refundable: Record<string,number>;
};
type Props = {
  id: number; start?: {slot:number; purpose?:number; depart?:"GROUP"|"SEPARATE"}; matched: boolean; busy: boolean; priceDetails: () => void;
  editFee: () => void; legacy: () => void; refresh: () => void;
  discountAction: ReactNode; discountAmount: number;
  completed: () => void; claim: (id: string) => ReactNode; escalate: () => void;
};
const button = "min-h-11 rounded-lg border border-[#0F2A43]/25 bg-white px-3 py-2 text-sm font-bold hover:border-[#80632F] disabled:opacity-50";
const primary = "min-h-11 rounded-lg bg-[#0F2A43] px-4 py-2 text-sm font-bold text-white hover:bg-[#091E30] disabled:opacity-50";
const field = "block min-h-11 w-full min-w-0 rounded-lg border border-slate-400 bg-white px-3 py-2 text-base font-semibold";
const invalid = (s:string) => !/^\d+$/.test(s) || !Number.isSafeInteger(Number(s));
const cash = (v:number) => money(Math.abs(v));
const row = (label:string,n:number) => <div className="flex flex-wrap justify-between gap-x-2"><span>{label}</span><strong>{money(n)}</strong></div>;

export default function StayCheckout(props: Props) {
  const {id, start, refresh} = props;
  const router = useRouter();
  const {localize:t} = useLanguage();
  const [view,setView] = useState<View>();
  const [scope,setScope] = useState(start?.slot ?? 0);
  const [purpose,setPurpose] = useState(start?.purpose??0);
  const [tender,setTender] = useState<Tender>();
  const [credit,setCredit] = useState<string>();
  const [payer,setPayer] = useState<number>();
  const [depart,setDepart] = useState<"GROUP"|"SEPARATE"|undefined>(start?.depart);
  const [error,setError] = useState("");
  const [notice,setNotice] = useState("");
  const [review,setReview] = useState(false);
  const [saving,setSaving] = useState(false);
  const [decision,setDecision] = useState<{id:string;revision:string;type:"CASH"|"BANK"|"TRANSFER"}>();
  const writing = useRef(false);
  const serial = useRef(0);
  const noticeRef = useRef<HTMLParagraphElement>(null);
  const warningRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    // A balance update can replace or disable the button that opened the tender.
    // Keep the modal's normal focus restoration when that button still works.
    if (!tender && document.activeElement === document.body) {
      (warningRef.current ?? noticeRef.current)?.focus();
    }
  }, [tender]);
  const url = "/api/reservations/"+id+"/room-departures/settlement";
  const load = useCallback(async () => {
    const seq = ++serial.current;
    const response = await apiClient.get<{data:View}>(url);
    if (seq !== serial.current) return;
    const v = response.data.data;
    setView(v);
    return v;
  },[url]);
  const revision = view?.revision;
  const operator = view?.operator;
  const shift = view?.shiftId;
  const refreshRef = useRef(refresh);
  useEffect(()=>{refreshRef.current=refresh;},[refresh]);
  const current = view?.rooms.find(r=>r.slotId===(scope || purpose));
  const relevant = current?.revision ?? revision;
  useEffect(()=>{
    let canceled=false;
    const update = async () => {
      if (writing.current || canceled || document.hidden) return;
      try {
        const next = await load();
        if(!next || canceled) return;
        const nextRoom = next.rooms.find(r=>r.slotId===(scope || purpose));
        const nextRevision = nextRoom?.revision ?? next.revision;
        if (revision && next.revision!==revision) refreshRef.current();
        if (operator && (operator!==next.operator || shift!==next.shiftId)
            || (scope>0 || purpose>0) && nextRoom?.status!=="OPEN") {
          setReview(true);
          setDecision(undefined); setCredit(undefined); setPayer(undefined); setDepart(undefined);
          setError(t("Ca, nhân viên hoặc căn đã đổi. Đóng hộp thu và kiểm tra lại phiếu.",
            "Shift, cashier or room changed. Close the payment dialog and review the statement."));
          if (nextRoom?.status!=="OPEN") {
            setScope(0); setPurpose(0); setTender(undefined);
          }
          return;
        }
        if(decision && decision.revision!==next.revision || relevant && relevant!==nextRevision && (tender || depart || credit!==undefined || decision)) {
          setReview(true);
          setDecision(undefined);
        }
      } catch(e) {
        if(!canceled) setError(getApiErrorMessage(e,t("Không tải được phiếu. Hãy kiểm tra lại.","Unable to load the statement.")));
      }
    };
    void update();
    const timer=window.setInterval(update,5000);
    window.addEventListener("focus",update);
    return ()=>{ canceled=true; window.clearInterval(timer); window.removeEventListener("focus",update); };
  },[load,scope,purpose,relevant,tender,depart,credit,decision,t,operator,shift,revision,props.discountAmount]);
  function select(slot:number, target=0) {
    setScope(slot); setPurpose(target); setTender(undefined); setPayer(undefined);
    setCredit(undefined); setDepart(undefined); setDecision(undefined);
    setError(""); setNotice(""); setReview(false);
  }
  function openQr(transactionId:string){
    browserSession.setItem("staff_room_folio_transaction",transactionId);
    browserSession.setItem("stay_return:"+id,JSON.stringify({slot:scope,purpose,depart}));
    router.push("/booking/payment-result?transactionId="+encodeURIComponent(transactionId));
  }
  async function write(kind:string, line?:Line, fields:Record<string,unknown>={}) {
    if(!view || writing.current || review || props.busy) return;
    writing.current=true;
    ++serial.current;
    setSaving(true); setError(""); setNotice("");
    const data={action:kind,slotId:line?.slotId,revision:line?.revision ?? view.revision,
      operator:view.operator,shiftId:view.shiftId,...fields};
    const key="stay:"+id+":"+JSON.stringify(data);
    try {
      const {data:reply}=await apiClient.post<{data:{transactionId?:string}}>(url,data,
        {headers:{"Idempotency-Key":getOrCreateIdempotencyKey(key)}});
      clearIdempotencyKey(key);
      if(kind==="CLOSE"){ props.completed(); return; }
      if(kind==="SEPAY" && reply.data.transactionId){openQr(reply.data.transactionId); return;}
      // Keep this response authoritative while the tender dialog unmounts.
      // Changing tabs or closing a dialog must not invalidate a committed read.
      const updated=await load();
      setTender(undefined); setDecision(undefined); setCredit(undefined); setReview(false);
      if(kind==="SEPARATE" || kind==="GROUP") select(-1);
      refresh();
      if(kind==="CASH"){
        const receipt=updated?.sources.find(p=>p.paymentId===reply.data.transactionId && p.method==="CASH");
        if(!receipt || !receipt.received || receipt.slotId && !receipt.originalRoom){
          setReview(true);
          setError(t("Kiểm tra biên nhận trong lịch sử trước khi thu tiếp.","Check the receipt in history before collecting again."));
          return;
        }
        const target=receipt.slotId ? t("Căn","Room")+" "+receipt.originalRoom : t("Toàn đơn","Whole stay");
        setNotice(target+" · "+t("Đã thu tiền mặt","Cash received")+" "+money(receipt.received)
          +". "+t("Khách vẫn đang ở.","Stay remains open."));
        return;
      }
      setNotice(kind==="TRANSFER"?t("Đã chuyển vào tiền chung.","Transferred to the group.")
        :kind==="REFUND"?t("Đã tạo hồ sơ hoàn, chưa xác nhận chi.","Refund opened. Payment not confirmed.")
        :t("Đã cập nhật phiếu.","Statement updated."));
    } catch(e) {
      setTender(undefined); setDecision(undefined); setReview(true);
      setError(getApiErrorMessage(e,t("Chưa rõ kết quả. Kiểm tra lịch sử trước khi tiếp tục.","Check history before continuing.")));
      await load().catch(()=>undefined);
    } finally {writing.current=false;setSaving(false);}
  }
  const busy=props.busy||saving;
  const retry=async()=>{
    setTender(undefined); setDecision(undefined); setPayer(undefined); setCredit(undefined);
    try {await load();refresh();setError("");setReview(false);}
    catch(e){setError(getApiErrorMessage(e,t("Không thể làm mới phiếu.","Cannot refresh statement.")));}
  };
  const warning=(review || error) && <div ref={warningRef} tabIndex={-1} role="alert" className="my-2 rounded-xl bg-amber-50 p-3 text-sm text-amber-950">
    {error || t("Dữ liệu đã thay đổi. Kiểm tra lại căn, người nộp, phí và nguồn tiền.","Room, payer, charges or credit changed. Review the statement.")}
    <button type="button" className={button+" mt-1 block"} disabled={busy} onClick={()=>void retry()}>{t("Kiểm tra lại trạng thái","Refresh status")}</button>
  </div>;
  if(!view) return <div className="p-5">{warning || t("Đang đối soát…","Checking payments…")}</div>;
  const whole=scope===0;
  const active=view.rooms.filter(r=>r.status==="OPEN");
  const people=view.rooms.flatMap(r=>r.guests);
  const who=(key?:number)=>people.find(p=>p.id===key)?.name ?? t("Xác minh theo nguồn gốc","Verify against receipt");
  const channel=(source:Source)=>source.method==="CASH"?t("Tiền mặt","Cash")
    :source.method==="SEPAY"?t("Chuyển khoản","Bank transfer"):t("Kênh khác","Other method");
  const receiptStatus:Record<string,string>={
    PENDING:t("Chờ thanh toán","Pending"), SUCCESS:t("Đã nhận","Received"),
    FAILED:t("Không thành công","Failed"), CANCELLED:t("Đã hủy","Cancelled"),
    REFUNDED:t("Đã hoàn","Refunded"), REFUND_PENDING:t("Đang hoàn tiền","Refund pending"),
  };
  const picked=payer ?? (current?.guests.length===1 ? current.guests[0].id : undefined);
  const shared=credit??String(current?.reserved??0);
  const amount=Number(shared);
  const bad=invalid(shared)||amount>(current?.maximum??0);
  const due=current?current.cost-current.paid-(bad?0:amount):view.due-view.groupSurplus;
  const groupTools=!view.legacy && !view.sources.some(p=>p.payerId) && view.rooms.every(r=>!r.reserved && !r.handedOverAt && !r.fee && !r.services.length);
  const ready=!view.blocked&&!view.surplus&&!view.due;
  const stop=busy || review || !!error || !!(current?.blocked??view.blocked) || bad;
  const status=(line:Line)=> line.status==="GROUP"?t("Đã trả gộp","Grouped checkout")
    :line.status==="SEPARATE"?t("Đã chốt riêng","Invoiced separately"):t("Đang ở","In house");
  const roomName=(line:Line)=>(t("Căn","Room")+" ")+line.name;
  const balance=(line:Line)=>line.blocked?t("Chờ đối soát","Pending review")
    :line.surplus?(t("Trả trước dư","Prepaid credit")+" ")+money(line.surplus)
    :!line.due?t("Đã thu đủ","Paid"):ready?t("Toàn đơn đã đủ","Group is covered"):(t("Còn thiếu","Due")+" ")+money(line.due);
  const amountLine=(n:number)=> n>0?(t("Còn thiếu","Due")+" ")+cash(n):n<0?(t("Trả trước dư","Prepaid credit")+" ")+cash(n):t("Đã thu đủ","Paid");
  const groupLabel=view.due?(t("Toàn đơn còn thiếu","Group due")+" ")+money(view.due)
    :ready?t("Toàn đơn đã đủ","Group is covered"):t("Toàn đơn còn khoản cần xử lý","Group has unresolved items");
  const projection=(n:number)=>{
    const extra=current?Math.max(0,current.paid+n-current.cost)-current.surplus:0;
    const difference=view.difference-n;
    const privateSurplus=view.surplus-view.groupSurplus+extra;
    return <div className="mt-2 rounded-lg bg-[#F1F0EA] p-3 text-sm">
      {row(t("Toàn đơn còn thu","Group still due"),Math.max(0,difference+privateSurplus))}
      {row(t("Tổng dư sau thu","Total credit after payment"),Math.max(privateSurplus,-difference))}
      {current && row(t("Chung còn dành sau thu","Shared credit retained"),Math.max(0,Math.min(amount,current.cost-current.paid-n)))}
    </div>;
  };
  const creditField=current && !view.unresolvedTransfer && (view.free>0 || current.reserved>0) && <div className="mt-3 rounded-lg bg-[#F1F0EA] p-3">
    {row(t("Chung còn có thể sử dụng","Available shared credit"),view.free)}
    <label className="mt-2 block font-semibold">{t("Sử dụng tiền đã thu","Use shared receipts")}
      <input type="text" inputMode="numeric" autoComplete="off" className={field} value={shared}
        aria-invalid={bad} disabled={busy||current.blocked} onFocus={e=>e.target.select()} onChange={e=>setCredit(e.target.value)}/>
    </label>
    <div className="mt-2 flex flex-wrap gap-2">
      <button type="button" className={button} disabled={busy||current.blocked} onClick={()=>setCredit("0")}>{t("Không sử dụng","Do not use")}</button>
      <button type="button" className={button} disabled={busy||current.blocked} onClick={()=>setCredit(String(current.maximum))}>{t("Dùng tối đa","Use maximum")} · {money(current.maximum)}</button>
      {amount!==current.reserved && !depart && !tender && <button type="button" className={primary} disabled={stop}
        onClick={()=>void write("RESERVE",current,{useShared:amount})}>{(t("Xác nhận dùng","Apply")+" ")}{money(amount||0)}</button>}
    </div>
    {bad && <p role="alert">{(t("Nhập số nguyên từ 0 đến","Enter a whole amount from 0 to")+" ")}{money(current.maximum)}</p>}
  </div>;
  const qrInUse=!!current && view.waiting>0 && !current.blocked;
  const actions=<>
    <CheckoutTenderActions disabled={stop} qrDisabled={qrInUse} onCash={()=>setTender({method:"CASH",operator:view.operator})}
      onQr={()=>setTender({method:"SEPAY",operator:view.operator})}/>
    {qrInUse && <p>{t("Căn khác đang có mã QR. Kiểm tra mã đó trước khi tạo mã mới.","Review the other room’s pending QR before creating another.")}</p>}
  </>
  const collect=due<=0?<details className="mt-3"><summary className="min-h-10 cursor-pointer font-bold underline">{t("Thu thêm","Collect more")}</summary>{actions}</details>:actions;
  const rights=(line?:Line)=>{
    const eligible=line?.refundable??view.refundable;
    const firstAssigned=!line && Object.keys(eligible).find(id=>view.settlerSources?.includes(id));
    return Object.entries(eligible).map(([key,value])=>{
      const source=view.sources.find(s=>s.paymentId===key);
      if(!source) return null;
      const assigned=!line && view.settlerSources?.includes(key);
      const recipient=assigned?view.finalSettler:undefined;
      const waiting=assigned && (!recipient || view.disputed);
      const choice = (type:"CASH"|"BANK"|"TRANSFER") => setDecision({
        id: (line?.slotId ?? "group") + ":" + key, revision:view.revision, type,
      });
      const selected=decision?.id===(line?.slotId ?? "group")+":"+key && decision.revision===view.revision?decision:undefined;
      const move=selected?.type==="TRANSFER";
      const disabled=busy||review||!!error||(line?.blocked??view.blocked);
      return <div key={key} className="mt-3 rounded-xl border border-amber-300 bg-amber-50 p-3">
        <strong>{line?roomName(line):t("Tiền chung","Shared credit")} · {who(source.payerId)}</strong>
        <p className="break-words text-xs">{source.reference} · <span className="inline-block">{channel(source)}</span></p>
        {assigned && <p>{t("Phần chưa dùng từ căn","Unused credit from room")} {source.originalRoom}</p>}
        {row(t("Hoàn lại cho khách","Return to guest"),value)}
        {waiting ? <div className="mt-2 space-y-2">
          <p role="status">{t("Chờ xác minh người thanh toán cuối cùng. Chưa chi khoản này.","Verify the final settler before paying this amount.")}</p>
          {view.disputed ? <p>{t("Hồ sơ không khớp. Hãy báo quản trị viên để đối soát.","Conflicting information. Request a review.")}</p>
            : key===firstAssigned && <form key={[view.revision,operator,shift].join(":")} onSubmit={e=>{
              e.preventDefault();
              const recipientId=Number(new FormData(e.currentTarget).get("recipient"));
              if(recipientId) void write("VERIFY_SETTLER",undefined,{recipientId,confirmed:true});
            }}>
              <label className="block font-semibold">{t("Người quyết toán toàn đơn","Final settler for this booking")}
                <select className={field} name="recipient" required defaultValue="" disabled={disabled}>
                  <option value="" disabled>{t("Chọn sau khi xác minh","Choose after verification")}</option>
                  {view.rooms.flatMap(r=>r.guests.map(g=><option key={g.id} value={g.id}>{g.name} · {roomName(r)} · #{g.id}</option>))}
                </select>
              </label>
              <p className="my-2 text-sm">{t("Người này nhận phần chưa dùng của các khoản đã được khách đồng ý chuyển quyền trong đơn.","This guest receives the unused amounts assigned by consent on this booking.")}</p>
              <button type="submit" disabled={disabled} className={primary}>{t("Xác nhận người quyết toán","Confirm final settler")}</button>
            </form>}
        </div> : <>
        {recipient && <p className="font-bold">{t("Người nhận đã xác minh","Verified recipient")} · {recipient.name} · #{recipient.id}</p>}
        <div className="mt-2 flex flex-wrap gap-2">
          <button type="button" disabled={disabled} className={button} onClick={()=>choice("CASH")}>{t("Hoàn tiền mặt","Cash refund")}</button>
          <button type="button" disabled={disabled} className={button} onClick={()=>choice("BANK")}>{t("Hoàn QR","Bank refund")}</button>
          {line && <button type="button" disabled={disabled} className={button} onClick={()=>choice("TRANSFER")}>{t("Chuyển vào tiền chung","Transfer to group")}</button>}
        </div>
        {selected && <div className="mt-3 space-y-2 border-t border-amber-300 pt-3">
          {row(t("Dự kiến toàn đơn còn thu","Expected group due"),Math.max(0,view.due-(move?value:0)))}
          {row(t("Tổng dư còn xử lý sau bước này","Credit after this step"),move?view.surplus-Math.min(value,view.due):view.surplus-value)}
          {move && <p>{t(`Chỉ xác nhận khi khách đồng ý chuyển ${money(value)} từ căn ${line?.name} vào tiền chung của đoàn và để người thanh toán cuối cùng nhận lại phần chưa dùng.`,
            `Confirm only if the guest agrees to share ${money(value)} from room ${line?.name} with the group and let the final settler receive the unused balance.`)}</p>}
          {!move && recipient && <p>{t("Người nhận","Recipient")} · {recipient.name} · {money(value)} · {selected.type==="CASH"?t("Tiền mặt","Cash"):"QR"}</p>}
          <button type="button" className={primary} disabled={disabled} onClick={()=>void write(move?"TRANSFER":"REFUND",line,{
            paymentId:key,payerId:source.payerId,amount:value,confirmed:true,
            transferConsent:move?"FINAL_SETTLER":undefined,recipientId:recipient?.id,
            channel:move?undefined:selected.type==="CASH"?"CASH_AT_COUNTER":"MANUAL_BANK_TRANSFER"})}>
            {move?(t("Khách đồng ý chuyển","Consent received, transfer")+" ")+money(value)+(" "+t("vào tiền chung","to group"))
              :(t("Tạo hồ sơ hoàn","Open refund")+" ")+money(value)+(selected.type==="CASH"?(" "+t("tiền mặt","cash")):" QR")}</button>
          <button type="button" className={button} onClick={()=>setDecision(undefined)}>{t("Hủy","Cancel")}</button>
        </div>}
        </>}
      </div>;
    });
  };
  const open=active[0];
  const history=view.sources.filter(p=>whole || scope===-1 || p.slotId===scope);
  const pending=history.filter(p=>p.status==="PENDING" || p.unmatched>0);
  const matchedAmounts = (source: Source) => {
    // Use the server's allocation for this receipt. A different room's credit
    // and the amount outside the order cannot pay for this stay.
    const target = source.slotId == null ? view : view.rooms.find(r => r.slotId === source.slotId);
    if (!target) return null;
    const credit = target.refundable[source.paymentId] ?? 0;
    return <>
      {row(t("Cấn chi phí","Applied to charges"),source.accepted - credit)}
      {row(t("Dư hợp lệ","Prepaid credit"),credit)}
    </>;
  };
  const allocation=current && <details className="mt-3">
    <summary className="min-h-10 cursor-pointer font-bold">{t("Dịch vụ và phụ phí của căn","Room services and fees")} · {money(current.fee+current.service)}</summary>
    <form key={[current.revision,operator,shift].join(":")} className="space-y-2" onSubmit={e=>{
      e.preventDefault();
      const form=new FormData(e.currentTarget);
      const services=view.services.map(s=>({orderId:s.id,quantity:Number(form.get("service-"+s.id))})).filter(s=>s.quantity>0);
      void write("ALLOCATE",current,{services,fee:Number(form.get("fee"))});
    }} onKeyDown={e=>{if(e.key==="Enter" && e.target instanceof HTMLInputElement)e.preventDefault();}}>
      {view.services.map(s=><label key={s.id} className="block">{s.name} · {t("Số lượng","Quantity")}
        <input type="number" className={field} min="0" max={s.quantity} name={"service-"+s.id}
          defaultValue={current.services.find(x=>x.orderId===s.id)?.quantity??0}/></label>)}
      <label className="block">{t("Phụ phí từ đơn","Fee from the order")} · {(t("Tối đa","Up to")+" ")}{money(current.fee+view.remainingFee)}
        <input className={field} type="number" inputMode="numeric" min="0" max={current.fee+view.remainingFee} name="fee" defaultValue={current.fee}/></label>
      <button type="button" className={button} onClick={props.editFee}>{t("Thêm / sửa phụ phí","Add / edit fee")}</button>
      <button className={button} type="submit" disabled={stop}>{t("Xác nhận phân bổ","Assign to room")}</button>
    </form>
  </details>;
  const canDepart=current && current.status==="OPEN" && !whole;
  return <div className="space-y-4 p-4 text-sm leading-6 tabular-nums text-[#0F2A43] [overflow-wrap:anywhere] sm:p-6">
    <div role="tablist" aria-label={t("Phạm vi","Scope")} className="grid grid-cols-2 rounded-xl bg-[#F1F0EA] p-1">
      {[t("Toàn đơn","Whole stay"),t("Theo căn","By room")].map((name,i)=>
        <button role="tab" type="button" key={name} disabled={busy} aria-selected={whole===(i===0)}
          onClick={()=>select(i===0?0:-1)} className={"min-h-11 rounded-lg text-sm font-bold "+(whole===(i===0)?"bg-[#0F2A43] text-white":"")}>{name}</button>)}
    </div>
    {warning}
    {notice && <p ref={noticeRef} tabIndex={-1} role="status" className="rounded-lg bg-emerald-50 p-2 font-semibold text-emerald-900">{notice}</p>}
    <div className={"rounded-xl border p-4 "+(ready?"border-emerald-200 bg-emerald-50":"border-amber-300 bg-amber-50")}>
      <div className="flex flex-wrap justify-between gap-1"><strong className="text-base">{groupLabel}</strong>
        <span>{t("Đang ở","In house")} · {active.length}/{view.rooms.length}</span></div>
      {view.surplus>0 && row(t("Dư cần xử lý","Credit to resolve"),view.surplus)}
      {view.unresolvedTransfer ? <p role="alert">{t(
        "Chưa xác định được nguồn tiền chuyển chung. Hãy báo quản lý đối soát biên nhận trước khi hoàn hoặc chốt đơn.",
        "The transferred credit cannot be traced. Ask a manager to reconcile the receipt before refunding or closing the booking."
      )}</p> : view.blocked && <p>{t("Đang chờ thu, hoàn hoặc đối soát. Kiểm tra lịch sử trước khi tiếp tục.","Payment, refund or reconciliation pending. Check history.")}</p>}
      {whole && <>
        {props.discountAmount > 0 && <div className="flex justify-between gap-2 text-emerald-800">
          <span>{t("Đã giảm trên toàn đơn", "Whole stay discount applied")}</span><b>− {money(props.discountAmount)}</b>
        </div>}
        {row(t("Chi phí chưa lập hóa đơn","Unbilled charges"),view.total)}
        {row(t("Tiền đã thu","Accepted receipts"),view.sources.reduce((sum,p)=>sum+p.accepted,0))}
        {view.sources.some(p=>p.received!==p.accepted) && row(t("Thực nhận trước hoàn","Received before refunds"),view.gross)}
        {row(t("Đã hoàn","Refunded"),view.refunded)}
        {row(t("Thu ròng thực tế","Net received"),view.net)}
        {row(t("Tiền được trừ lần này","Credit applied now"),Math.max(0,view.applicable-view.surplus))}
        {row(view.difference<0?t("Chênh lệch ròng · Thu dư","Net difference · Credit")
          :t("Chênh lệch ròng","Net difference"),Math.abs(view.difference))}
      </>}
      {!view.unresolvedTransfer && row(t("Chung còn có thể sử dụng","Shared credit available"),view.free)}
      {view.held>0 && row(t("Giữ tạm cho QR","Temporary QR hold"),view.held)}
    </div>
    {view.legacy && <button type="button" className={button} onClick={props.legacy}>{t("Mở phiếu đang xử lý","Open active room folio")}</button>}
    {pending.map(p=><div key={p.paymentId} className="rounded-xl bg-sky-50 p-3">
      <b>{p.label} · {p.unmatched?t("Đã nhận tiền · Chờ đối soát","Received · Review pending"):t("Chờ khách chuyển","Waiting for transfer")}</b>
      {row(t("Lệnh QR","QR order"),p.expected)}
      {row(t("Thực nhận","Received"),p.received)}
      {row(t("Đã áp dụng","Accepted"),p.accepted)}
      {!!p.unmatched && matchedAmounts(p)}
      {!!p.unmatched && <>
        {row(t("Ngoài lệnh","Unmatched"),p.unmatched)}
        <p>{t("Chưa thu lại khoản đang đối soát. Kiểm tra giao dịch và hồ sơ hoàn.",
          "Do not collect again. Check the payment and refund status.")}</p>
      </>}
      {p.status==="PENDING" && !view.legacy && <button type="button" disabled={busy} className={button} onClick={()=>openQr(p.paymentId)}>
        {t("Mở lại QR hoặc kiểm tra để hủy","Reopen QR or review cancellation")}</button>}
    </div>)}
    {view.claims.filter(c=>whole || scope===-1 || c.slotId===scope).map(c=><div key={c.id} className="rounded-xl border border-slate-200 p-3">
      <b>{c.status==="SUCCEEDED"?t("Đã hoàn","Refunded"):t("Xử lý hoàn tiền","Process refund")} · {money(c.amount)} · {c.verifiedReceiver??c.recipientName??c.payerName??who(c.payerId)}</b>
      {c.payerName && c.payerName!==c.verifiedReceiver && <p>{t("Người nộp gốc","Original payer")} · {c.payerName}</p>}
      {c.cashSource && <p>{c.cashSource==="OFF_SHIFT"?t("Quản lý chi ngoài ca","Outside shift"):t("Quỹ ca","Cash drawer")}</p>}
      {c.recipientId && <p>{t("Người nộp gốc","Original payer")} · {who(c.payerId)} · {t("Người nhận","Recipient")} #{c.recipientId}</p>}
      <p className="break-words text-xs">{t("Nguồn thu","Receipt")} · {view.sources.find(s=>s.paymentId===c.paymentId)?.reference ?? t("Cần xác minh","Check receipt")} · <span className="inline-block">{c.channel==="CASH_AT_COUNTER"?t("Hoàn tiền mặt","Cash refund"):t("Hoàn QR","QR refund")}</span></p>
      {c.status==="AWAITING_CUSTOMER_INFO" && <p>{c.recipientName
        ? t("Chỉ lưu tài khoản đúng tên người nhận đã xác minh cho khoản này.","Use only the verified recipient’s bank account for this refund.")
        : t("Xác minh đúng người nhận. Khách bổ sung thông tin tại Đơn của tôi.","Verify the recipient. Guests can add bank details under My bookings.")}</p>}
      {c.status!=="SUCCEEDED" && props.claim(c.id)}
    </div>)}
    {whole && <div className="space-y-2">
      <p className="font-bold">{t("Căn sắp trả","To check out")} · {active.map(l=>l.name).join(", ")||"—"}</p>
      {row(t("Chi phí chung và điều chỉnh","Shared costs and adjustments"),view.commonCost)}
      {row(t("Đã chốt riêng","Separately settled"),view.issued)}
      {view.rooms.map(r=><div className="rounded-lg border border-slate-200 p-3" key={r.slotId}>
        <div className="flex flex-wrap justify-between gap-2"><b>{roomName(r)} · {status(r)}</b><b>{money(r.cost)}</b></div>
        {r.status!=="SEPARATE" && <p>{roomName(r)} {r.due===0 && !r.surplus && !r.blocked?t("đã đủ","paid"):balance(r)} · {t("Riêng","Private")} {money(r.paid)} · {t("Chung đã dành","Reserved")} {money(r.reserved)}</p>}
        {rights(r)}
      </div>)}
      {rights()}
      {view.due>0 && <p className="rounded-lg bg-[#F1F0EA] px-3 py-2">{t("Công nợ chung của đơn. Xác minh với đoàn và bàn giao số còn thiếu cho ca tiếp theo.","Group balance. Confirm with the party and hand over the remaining amount.")}</p>}
      {active.length===1 && open && <div className="flex flex-wrap gap-2">
        <button className={purpose?button:primary} type="button" onClick={()=>select(0)}>{t("Thu cho đoàn","Collect for group")}</button>
        <button className={purpose?primary:button} type="button" onClick={()=>select(0,open.slotId)}>{(t("Thu cho căn","Collect for room")+" ")}{open.name}</button>
      </div>}
      {purpose>0 && creditField}
      {!view.legacy && !view.blocked && collect}
    </div>}
    {!whole && <>
      <div className="flex flex-wrap gap-2">
        {active.length>0 && <button type="button" className={primary} disabled={busy} onClick={()=>select(0)}>{t("Trả hết","Check out all")}</button>}
        {groupTools && !current && active.length>1 && <button type="button" className={button} disabled={busy} onClick={props.legacy}>
          {t("Trả nhóm căn","Group room checkout")}</button>}
        {current && <button className={button} type="button" onClick={()=>select(-1)}>{t("Danh sách căn","Room list")}</button>}
      </div>
      {canDepart && <div className="rounded-xl border border-slate-200 p-3">
        <h3 className="text-lg font-bold">{roomName(current)} · {status(current)}</h3>
        <p>{current.guests.map(g=>g.name).join(", ")}</p>
        {row(t("Tổng phiếu","Room total"),current.cost)}
        {row(t("Đã thu riêng còn áp dụng","Private credit"),current.paid)}
        {row(t("Chung đã dành","Reserved"),current.reserved)}
        {allocation}
        {depart && <fieldset className="my-2 flex flex-wrap gap-2">
          {(["GROUP","SEPARATE"] as const).map(mode=><label key={mode} className={button}>
            <input type="radio" className="mr-2" name="billingMode" checked={depart===mode}
              onChange={()=>{setDepart(mode);setCredit(undefined);setDecision(undefined);}}/>
            {mode==="GROUP"?t("Gộp vào hóa đơn cuối","Include on final bill"):t("Thanh toán riêng","Invoice separately")}</label>)}
        </fieldset>}
        {depart!=="GROUP" && (!ready||depart==="SEPARATE"?creditField:
          <details><summary className="min-h-10 cursor-pointer font-bold">{t("Thu riêng","Collect for room")}</summary>{creditField}{collect}</details>)}
        <p className="mt-2 font-bold">{current.blocked?balance(current):depart==="GROUP"||ready&&!depart?groupLabel:amountLine(due)}</p>
        {!current.blocked && depart!=="GROUP" && (!ready||depart==="SEPARATE") && collect}
        {!!current.surplus && rights(current)}
        {!depart?<button className={primary+" mt-3"} type="button" disabled={busy}
          onClick={()=>{if(active.length===1) select(0);else {setDepart("GROUP");setCredit(undefined);}}}>
            {(t("Trả căn","Check out room")+" ")}{current.name}</button>:<>
          <p className="mt-3">{t("Tiếp tục ở","Staying")} · {active.filter(r=>r!==current).map(r=>r.name).join(", ")}</p>
          <button type="button" className={primary+" mt-2 w-full"} disabled={stop||current.surplus>0||(depart==="SEPARATE"&&due!==0)}
            onClick={()=>void write(depart,current,{useShared:depart==="GROUP"?0:amount})}>
            {(t("Xác nhận trả căn","Confirm checkout of room")+" ")}{current.name}</button>
          <button type="button" className={button+" mt-2"} onClick={()=>setDepart(undefined)}>{t("Quay lại","Back")}</button>
        </>}
        {current.handedOverAt?<p>{t("Đã xác nhận bàn giao","Handover confirmed")} · {current.handedOverAt.replace("T"," ").slice(0,19)}</p>
          :<details className="mt-3"><summary className="cursor-pointer font-bold">{t("Ghi nhận bàn giao thực tế","Record actual handover")}</summary>
            <p>{t("Chỉ ghi khi đã nhận lại căn. Chưa trả phòng hoặc chốt tiền.","Only after taking the room back. This does not close the stay or bill.")}</p>
            <button type="button" className={button} disabled={stop} onClick={()=>void write("HANDOVER",current,{confirmed:true})}>
              {(t("Xác nhận đã nhận lại căn","Confirm handover of room")+" ")}{current.name}</button></details>}
      </div>}
      {!canDepart && view.rooms.map(r=><div key={r.slotId} className="rounded-xl border border-slate-200 p-3">
        <b>{roomName(r)} · {status(r)}</b>
        <p>{balance(r)}</p>
        <p>{t("Chi phí","Cost")} {money(r.cost)} · {t("Riêng","Private")} {money(r.paid)} · {t("Chung","Shared")} {money(r.reserved)}</p>
        {r.status==="OPEN" && <div className="mt-2 flex flex-wrap gap-2">
          <button type="button" className={button} onClick={()=>select(r.slotId)}>{(t("Xem căn","View room")+" ")}{r.name}</button>
          <button type="button" className={primary} onClick={()=>{
            if(active.length===1) select(0); else {select(r.slotId);setDepart("GROUP");}
          }}>{(t("Trả căn","Check out room")+" ")}{r.name}</button>
        </div>}
      </div>)}
    </>}
    <details className="rounded-xl border border-slate-200 p-3">
      <summary className="cursor-pointer font-bold">{t("Lịch sử và nguồn tiền","History and funding")} · {history.length}</summary>
      {history.map(p=><div key={p.paymentId} className="mt-2 border-t pt-2">
        <b>{p.label} · {channel(p)} · {who(p.payerId)}</b>
        <p className="break-words text-xs">{p.reference} · {receiptStatus[p.status]??t("Cần kiểm tra","Review required")} · <span className="inline-block">{p.time ? new Date(p.time).toLocaleString("vi-VN",{timeZone:"Asia/Ho_Chi_Minh"}):"—"}</span></p>
        {p.operatorId && <p>{t("Nhân viên","Operator")} #{p.operatorId} · {t("Ca","Shift")} {p.shiftId||"—"}</p>}
        {row(t("Thực nhận","Received"),p.received)}
        {row(t("Đã áp dụng","Accepted"),p.accepted)}
        {row(t("Đã hoàn","Refunded"),p.refunded)}
        {row(t("Đã chuyển chung","Transferred to group"),p.transferred)}
        {p.transferred>0 && <p>{view.unresolvedTransfer
          ? t("Chờ đối soát biên nhận để xác định người nhận khoản dư.","Reconcile the receipt before identifying the refund recipient.")
          : view.settlerSources?.includes(p.paymentId)
          ? t("Phần chưa dùng thuộc người thanh toán cuối cùng.","Unused credit belongs to the final settler.")
          : t("Giữ quyền nhận lại theo người nộp ban đầu.","The original payer retains refund rights.")}</p>}
        {row(t("Chờ đối soát","Unmatched"),p.unmatched)}
      </div>)}
    </details>
    <div className="flex flex-wrap gap-2 border-t pt-3">
      <button className={button} type="button" disabled={busy} onClick={()=>void retry()}>{t("Đối soát lại","Refresh")}</button>
      <button className={button} type="button" onClick={props.priceDetails}>{t("Xem cách tính","View calculation")}</button>
      <button className={button} type="button" onClick={props.editFee}>{t("Thêm phụ phí","Add fee")}</button>
      {whole && props.discountAction}
      <button className={button} type="button" onClick={props.escalate}>{t("Báo quản trị viên","Request review")}</button>
      {whole && <button className={primary} type="button" disabled={busy||!ready||!props.matched||review||!!error}
        onClick={()=>void write("CLOSE")}>{t("Hoàn tất trả phòng","Complete checkout")}</button>}
    </div>
    {tender && <CheckoutTenderDialog tender={tender} due={due} paid={view.capacityUsed ?? (view.applicable+view.issued+view.waiting)}
      selectedCredit={bad ? 0 : amount} scopeLabel={current ? roomName(current) : t("Toàn đơn","Whole stay")}
      busy={busy} disableSubmit={!picked||stop||(tender.method==="SEPAY" && qrInUse)} onCancel={()=>setTender(undefined)}
      context={<>
        {warning}
        <p className="mt-2 font-bold">{current?(t("Thu cho căn","Collect for room")+" ")+current.name:t("Thu cho đoàn","Collect for group")}</p>
        <label className="mt-2 block text-sm">{t("Người nộp theo hồ sơ","Payer on record")}
          <select className={field} value={picked??""} onChange={e=>setPayer(Number(e.target.value))}>
            <option value="">{t("Chọn người nộp","Select payer")}</option>
            {view.rooms.flatMap(r=>r.guests.map(g=><option key={g.id} value={g.id}>{g.name} · {roomName(r)} · #{g.id}</option>))}
          </select>
        </label>
        {creditField || (current && row(t("Tiền chung đang chọn","Selected credit"),amount))}
      </>} preview={projection} onConfirm={n=>void write(tender.method,current,{payerId:picked,amount:n,useShared:amount})}/>}
  </div>;
}
