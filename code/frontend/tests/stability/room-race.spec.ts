import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { verifiedQaPostgres } from '../qa/require-isolation';
import { qaData, walkInBody, type QaStay } from '../qa/room-folio-stay';
import { desk } from './settlement';

function rows(sql: string) {
  return execFileSync('docker', ['exec', verifiedQaPostgres(), 'psql', '-XAtq', '-U', 'hotel_qa',
    '-d', 'hotel_qa', '-v', 'ON_ERROR_STOP=1', '-c', 'BEGIN READ ONLY; ' + sql + '; COMMIT'], { encoding: 'utf8' }).trim();
}

test('P2-02 repeated single and reversed two-room races commit only one stay and its exact room set', async ({ request }) => {
  test.setTimeout(120000);
  const desks = [await desk(request), await desk(request, 'staff2')];
  const path = '/api/reservations/walk-in/v2';
  for (let i = 0; i < 8; i++) {
    const size = i < 6 ? 1 : 2;
    const rooms = (await desks[0].rooms()).slice(0, size);
    expect(rooms).toHaveLength(size);
    const previous = Number(rows('SELECT count(*) FROM reservations'));
    const ids = rooms.map(room => room.id).sort((a, b) => a - b);
    expect(ids.every(Number.isSafeInteger)).toBe(true);
    const bodies = [walkInBody(rooms, 'QA Desk A'), walkInBody([...rooms].reverse(), 'QA Desk B')];
    const keys = [randomUUID(), randomUUID()];
    const post = (n: number) => desks[n].post(path, bodies[n], keys[n]);
    const pair = await Promise.all([post(i % 2), post(1 - i % 2)]);
    expect(pair.map(res => res.status()).sort()).toEqual([201, 409]);
    const conflict = pair.find(res => res.status() === 409)!;
    expect((await conflict.json()).code).toBe(5011);
    const winner = pair[0].ok() ? i % 2 : 1 - i % 2;
    const { reservation } = await qaData<{ reservation: QaStay }>(pair.find(res => res.ok())!);
    expect(reservation.status).toBe('CHECKED_IN');
    expect(Number.isSafeInteger(reservation.id)).toBe(true);
    expect((await qaData<{ reservation: QaStay }>(await post(winner))).reservation.id).toBe(reservation.id);
    expect(Number(rows('SELECT count(*) FROM reservations'))).toBe(previous + 1);
    const slots = rows("SELECT rr.room_id,rt.reservation_id,rr.status,r.status FROM reservation_rooms rr " +
      "JOIN reservation_room_types rt ON rt.id=rr.reservation_room_type_id JOIN rooms r ON r.id=rr.room_id " +
      "WHERE rr.status IN ('CHECKED_IN','ASSIGNED') AND (rr.room_id IN (" + ids.join(',') +
      ") OR rt.reservation_id=" + reservation.id + ") ORDER BY rr.room_id");
    expect(slots.split(/\r?\n/)).toEqual(ids.map(id => [id, reservation.id, 'CHECKED_IN', 'CHECKED_IN'].join('|')));
    expect(rows('SELECT count(*) FROM payment_transactions WHERE reservation_id=' + reservation.id)).toBe('0');
    console.log('walk-in race', i + 1, size, pair.map(res => res.status()));
  }
});
