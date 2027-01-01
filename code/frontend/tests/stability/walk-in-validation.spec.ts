import { test, expect } from '@playwright/test';
import { desk } from './settlement';
import { walkInBody } from '../qa/room-folio-stay';

test('invalid walk-in list elements return a validation error without assigning the room', async ({ request }) => {
  const a = await desk(request);
  const room = (await a.rooms())[0];
  const data = walkInBody([room], 'QA validation');
  for (const bad of [{rooms:[null]}, {rooms:[...data.rooms,null]}, {priceOverrides:[null]}, {services:[null]}]) {
    const response = await a.post('/api/reservations/walk-in/v2', {...data,...bad});
    expect.soft(response.status(), Object.keys(bad)[0]).toBe(400);
    expect.soft((await a.rooms()).map(r=>r.id)).toContain(room.id);
  }
});

test('R32-002 cash requires reviewed total, operator and drawer before creating a stay', async ({ request }) => {
  const a = await desk(request);
  const [room] = await a.rooms();
  const path = '/api/reservations/walk-in/v2';
  const atPrice = (amount: number) => [{roomTypeId:room.roomTypeId, newUnitPrice:amount,
    reasonCode:'CONTRACTED_RATE',note:'Giá thỏa thuận'}];
  const body = {...walkInBody([room], 'QA Reviewed'), paymentOption:'CASH', priceOverrides:atPrice(300000)};
  Object.assign(body.rooms[0].guests[0], { cashPayer: true });
  const response = await a.post(path + '/quote', body);
  expect(response.status()).toBe(200);
  const {total, operatorId, shiftId} = (await response.json()).data;
  expect(total).toBe(300000);
  const command = {...body, paymentAmount:total, expectedTotal:total,
    expectedOperatorId:operatorId, expectedShiftId:shiftId};
  for (const [invalid, status] of [[body,400], [{...command,priceOverrides:atPrice(350000)},409],
    [{...command,priceOverrides:atPrice(250000)},409], [{...command,expectedOperatorId:operatorId+1},409],
    [{...command,expectedShiftId:shiftId+1},409]] as const) {
    const result = await a.post(path,invalid);
    expect(result.status(),await result.text()).toBe(status);
    expect((await a.rooms()).map(r=>r.id)).toContain(room.id);
  }
  const key = crypto.randomUUID();
  const created = await a.post(path,command,key);
  expect(created.status(),await created.text()).toBe(201);
  const replay = await a.post(path,command,key);
  expect(replay.status()).toBe(201);
  expect((await replay.json()).data.reservation.id).toEqual((await created.json()).data.reservation.id);
  expect((await a.post(path,{...command,paymentAmount:299999},key)).status()).toBe(409);
});
