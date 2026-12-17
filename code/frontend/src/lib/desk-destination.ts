// Never carry a reservation, action or another operator's query through sign-in.
const commonPages = new Set([
  '/dashboard/rooms', '/dashboard/reservations', '/dashboard/work-schedules',
  '/dashboard/cashier-shifts', '/dashboard/users', '/dashboard/guest',
  '/dashboard/contact-messages', '/dashboard/facilities', '/dashboard/room-types',
]);
const adminPages = new Set([
  '/dashboard/audit-logs', '/dashboard/statistics', '/dashboard/services',
  '/dashboard/settings', '/dashboard/business-days', '/dashboard/reconciliation-requests',
]);

export function deskDestination(path: string | null, role: 'ADMIN' | 'STAFF') {
  if (path && (commonPages.has(path) || (role === 'ADMIN' && adminPages.has(path)))) return path;
  return '/dashboard';
}
