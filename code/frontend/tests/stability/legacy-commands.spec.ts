import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { createFolioStay, qaData, type QaRoom } from '../qa/room-folio-stay';
import { desk, openDesk, stay } from './settlement';

type Snapshot = QaRoom & {version:number};
test('a missing room version or request key cannot overwrite another cashier cleaning the room',async ({request})=>{
  const a=await desk(request);
  const b=await desk(request,'staff2');
  const [room]=await a.rooms() as Snapshot[];
  const path='/api/rooms/'+room.id;
  const url=path+'/cleaning-status?cleaningStatus=';
  const current=await qaData<Snapshot>(await b.patch(url+'IN_PROGRESS&expectedVersion='+room.version,{}));
  expect(current.cleaningStatus).toBe('IN_PROGRESS');
  const unversioned=await a.patch(url+'CLEAN',{});
  expect.soft(unversioned.status()).toBe(409);
  const raw=(query:string,key?:string)=>request.patch(process.env.E2E_QA_API+url+query,{
    headers:{Authorization:'Bearer '+a.token,...(key?{'Idempotency-Key':key}:{})}});
  for (const response of [await raw('CLEAN'),await raw('CLEAN&expectedVersion='+current.version),
    await raw('CLEAN&expectedVersion='+current.version,'x'.repeat(129)),
    await raw('CLEAN&expectedVersion='+room.version,randomUUID())]) {
    expect.soft([400,409]).toContain(response.status());
  }
  expect.soft(await a.read<Snapshot>(path)).toMatchObject({cleaningStatus:'IN_PROGRESS',version:current.version});
  await qaData(await b.patch(url+'CLEAN&expectedVersion='+current.version,{}));
});

test('A to B to C with A occupied again will not move a different guest on a stale request',async ({request})=>{
  const a=await desk(request);
  const rooms=await a.rooms() as Snapshot[];
  const type=rooms.find(r=>rooms.filter(t=>t.roomTypeId===r.roomTypeId).length>=3)!.roomTypeId;
  const [one,two,three]=rooms.filter(r=>r.roomTypeId===type).slice(0,3);
  const first=await createFolioStay(a.post,[one],'QA First');
  const read=(room:Snapshot)=>a.read<Snapshot>('/api/rooms/'+room.id);
  const source=await read(one);
  const base='/api/rooms/'+one.id+'/transfer';
  const key=randomUUID();
  const original=()=>a.patch(base+'?expectedVersion='+source.version+'&targetVersion='+two.version,{targetRoomId:two.id},key);
  const moved=await qaData<Snapshot>(await original());
  const b=await read(two);
  expect(moved.version).toBe(b.version);
  await qaData(await a.patch('/api/rooms/'+two.id+'/transfer?expectedVersion='+b.version+'&targetVersion='+three.version,{targetRoomId:three.id}));
  for(const r of [one,two]) await qaData(await a.patch('/api/rooms/'+r.id+'/cleaning-status?cleaningStatus=CLEAN&expectedVersion='+(await read(r)).version,{}));
  const second=await createFolioStay(a.post,[one],'QA Second');
  const active=(room:Snapshot)=>a.read<{reservationId:number}>('/api/rooms/'+room.id+'/active-reservation');
  expect((await active(three)).reservationId).toBe(first.id);
  expect((await active(one)).reservationId).toBe(second.id);
  expect.soft((await original()).status()).toBe(409);
  expect((await a.patch(base+'?expectedVersion='+source.version+'&targetVersion='+two.version,{targetRoomId:two.id})).status()).toBe(409);
  const now=await read(one);
  const freshTarget=await read(two);
  const legacy=async(query:string)=>request.patch(process.env.E2E_QA_API+base+query,{
    data:{targetRoomId:two.id},headers:{Authorization:'Bearer '+a.token}});
  for(const reply of [await legacy(''),await legacy('?expectedVersion='+now.version+'&targetVersion='+freshTarget.version),
    await a.patch(base,{targetRoomId:two.id}),await a.patch(base+'?expectedVersion='+now.version,{targetRoomId:two.id})]){
    expect.soft(reply.status()).toBe(409);
  }
  expect.soft((await read(one)).status).toBe('CHECKED_IN');
  expect.soft((await read(two)).status).toBe('AVAILABLE');
  expect((await active(three)).reservationId).toBe(first.id);
  expect((await active(one)).reservationId).toBe(second.id);
});

test('legacy cash requests cannot skip the current amount, revision or idempotency key',async({request})=>{
  const s=await stay(request);
  const command=s.tender(await s.balance());
  const cash=(data:object,key?:string)=>request.post(process.env.E2E_QA_API+'/api/payments/cash',{
    data,headers:{Authorization:'Bearer '+s.token,...(key?{'Idempotency-Key':key}:{})}});
  for(const response of [await cash(command),await cash(command,'x'.repeat(129)),
    await cash({...command,expectedAmount:undefined},randomUUID()),
    await cash({...command,expectedAmount:command.expectedAmount+1},randomUUID()),
    await cash({...command,paymentRevision:undefined},randomUUID()),
    await cash({...command,paymentRevision:'wrong'},randomUUID())]){
    expect.soft([400,409]).toContain(response.status());
  }
  expect((await s.balance()).acceptedAmount).toBe(0);
  await s.cash();
  await s.close();
});

test('a delayed A to B response cannot announce B after another desk has moved the guest to C', async ({page,request}) => {
  const admin = await desk(request);
  const rooms = await admin.rooms() as Snapshot[];
  const type = rooms.find(r=>rooms.filter(t=>t.roomTypeId===r.roomTypeId).length>=3)!.roomTypeId;
  const [a,b,c] = rooms.filter(r=>r.roomTypeId===type);
  const booking = await createFolioStay(admin.post,[a],'QA delayed move');
  const balance = () => admin.read<{requiredAmount:number}>('/api/reservations/'+booking.id+'/checkout-reconciliation');
  const before = await balance();
  await openDesk(page,'/dashboard/rooms');
  const tile = (room:Snapshot) => page.locator('[data-operational-state][title^="Phòng #'+room.roomName+' ·"]');
  await tile(a).click({button:'right'});
  await page.getByText('Chuyển khách sang phòng khác',{exact:true}).click();
  await page.locator('#swap-room-target').selectOption(b.roomName);
  let movedTwice = false;
  await page.route('**/api/rooms/'+a.id+'/transfer**', async route => {
    const response = await route.fetch();
    const moved = await qaData<Snapshot>(response);
    await qaData(await admin.patch('/api/rooms/'+b.id+'/transfer?expectedVersion='+moved.version+'&targetVersion='+c.version,{targetRoomId:c.id}));
    movedTwice = true;
    await route.fulfill({response});
  });
  await page.getByRole('button',{name:'Xác nhận chuyển phòng'}).click();
  await expect.poll(()=>movedTwice).toBe(true);
  await expect(page.getByText(/Phòng đã thay đổi sau khi chuyển/)).toBeVisible();
  await expect(page.getByText(/Đã chuyển khách từ phòng/)).toHaveCount(0);
  await expect(tile(c)).toHaveAttribute('title',/Đang có khách|Đang ở|Có khách/i);
  expect(await admin.read('/api/rooms/'+c.id+'/active-reservation')).toMatchObject({reservationId:booking.id});
  expect((await balance()).requiredAmount).toBe(before.requiredAmount);
});
