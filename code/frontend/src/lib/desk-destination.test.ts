import { expect, it } from 'vitest';
import { deskDestination } from './desk-destination';

it('returns to a permitted section after sign-in', () => {
  expect(deskDestination('/dashboard/settings', 'STAFF')).toBe('/dashboard/settings');
  expect(deskDestination('/dashboard/rooms', 'STAFF')).toBe('/dashboard/rooms');
  expect(deskDestination('/dashboard/audit-logs', 'ADMIN')).toBe('/dashboard/audit-logs');
  expect(deskDestination('/dashboard/audit-logs', 'STAFF')).toBe('/dashboard');
});

it('defaults to the desk without reopening an old command or an external link', () => {
  for (const path of [null, '/dashboard/reservations?reservationId=1', '//example.invalid', '/login']) {
    expect(deskDestination(path, 'ADMIN')).toBe('/dashboard');
  }
});
