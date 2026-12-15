import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { desk, type Balance } from './settlement';
import { createFolioStay, qaData, walkInBody, type QaRoom } from '../qa/room-folio-stay';

test('lost room updates cannot overwrite housekeeping after another desk changes the room',async({request})=>{
  const a=await desk(request);
  const b=await desk(request,'staff2');
  const [room]=await a.rooms() as (QaRoom & {version:number})[];
  const path='/api/rooms/'+room.id+'/cleaning-status?cleaningStatus=';
  const key=randomUUID();
  const operation=path+'DIRTY'+(room.version==null?'':'&expectedVersion='+room.version);
  await qaData(await a.patch(operation,{},key)); // committed, client loses the response
  const current=await qaData<QaRoom & {version:number}>(await b.patch(path+'IN_PROGRESS&expectedVersion='+(await a.read<{version:number}>('/api/rooms/'+room.id)).version,{}));
  expect(current.cleaningStatus).toBe('IN_PROGRESS');
  const replay=await qaData<QaRoom>(await a.patch(operation,{},key));
  expect.soft(replay.cleaningStatus).toBe('IN_PROGRESS');
  expect.soft((await a.patch(path+'CLEAN&expectedVersion='+room.version,{},key)).status()).toBe(409);
  expect.soft((await a.patch(path+'DIRTY&expectedVersion='+(room.version??0),{})).status()).toBe(409);
  expect.soft(Number.isSafeInteger(current.version) && current.version>room.version).toBe(true);
  await qaData(await b.patch(path+'CLEAN&expectedVersion='+current.version,{}));
  expect((await a.rooms()).some(r=>r.id===room.id)).toBe(true);
});

test('lost transfer response is replayable and extension is applied only once',async({request})=>{
  const a=await desk(request);
  const rooms=await a.rooms();
  const [source,target]=rooms.filter(r=>rooms.filter(other=>other.roomTypeId===r.roomTypeId).length>1)
    .filter((r,_,rows)=>r.roomTypeId===rows[0].roomTypeId);
  const s=await createFolioStay(a.post,[source],'QA transfer');
  const base='/api/reservations/'+s.id;
  const version=async(id:number)=>(await a.read<{version:number}>('/api/rooms/'+id)).version;
  const path='/api/rooms/'+source.id+'/transfer?expectedVersion='+await version(source.id)+'&targetVersion='+await version(target.id);
  const key=randomUUID();
  const move=()=>a.patch(path,{targetRoomId:target.id},key);
  expect((await move()).status()).toBe(200);
  expect.soft((await move()).status()).toBe(200);
  expect.soft((await a.patch(path,{targetRoomId:source.id},key)).status()).toBe(409);
  expect(await a.read('/api/rooms/'+target.id+'/active-reservation')).toMatchObject({reservationId:s.id});
  const extended=walkInBody([target],'QA time',0,false,25).checkOut;
  const extension=randomUUID();
  const issue=()=>a.patch(base+'/extend',{newCheckOut:extended},extension);
  const first=await qaData<{checkOut:string}>(await issue());
  const balance=()=>a.read<Balance>(base+'/checkout-reconciliation');
  const due=await balance();
  expect(first.checkOut.slice(0,16)).toBe(extended.slice(0,16));
  expect((await qaData<{checkOut:string}>(await issue())).checkOut).toBe(first.checkOut);
  // Reconciliation recalculates the preview at read time. Compare the full response with
  // the two wall clock fields normalised and require successful timestamps on both reads.
  const stable=(snapshot:Balance)=>JSON.parse(JSON.stringify(snapshot,(field,value)=>{
    if(field!=='calculatedAt' && field!=='billableEnd') return value;
    expect(Number.isFinite(Date.parse(value))).toBe(true);
    return '<time>';
  }));
  expect(stable(await balance())).toEqual(stable(due));
  await qaData(await a.post('/api/payments/cash',{bookingId:s.id,purpose:'FINAL_PAYMENT',expectedAmount:due.outstandingAmount,paymentRevision:due.paymentRevision}));
  await qaData(await a.patch('/api/reservations/check-out/'+s.id,{}));
  for(const r of [source,target]) await qaData(await a.patch('/api/rooms/'+r.id+'/cleaning-status?cleaningStatus=CLEAN&expectedVersion='+await version(r.id),{}));
});

test('room maintenance returns the version used for the next cleaning action',async({request})=>{
  const a=await desk(request);
  const [room]=await a.rooms();
  const path='/api/rooms/'+room.id;
  type Versioned=QaRoom & {version:number};
  const started=await qaData<Versioned>(await a.patch(path+'/maintenance/start',{
    reason:'QA bảo trì',expectedCompletedDate:new Date(Date.now()+86400000).toISOString().slice(0,10)}));
  expect.soft(started.version).toBe((await a.read<Versioned>(path)).version);
  const completed=await qaData<Versioned>(await a.patch(path+'/maintenance/complete',{}));
  expect.soft(completed.version).toBe((await a.read<Versioned>(path)).version);
  const clean=await a.patch(path+'/cleaning-status?cleaningStatus=CLEAN&expectedVersion='+completed.version,{});
  expect(clean.status()).toBe(200);
  expect((await a.read<Versioned>(path)).cleaningStatus).toBe('CLEAN');
});
