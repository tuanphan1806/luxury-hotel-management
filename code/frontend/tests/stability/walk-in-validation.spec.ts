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
