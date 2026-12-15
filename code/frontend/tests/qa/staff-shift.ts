import { execFileSync } from 'node:child_process';
import { randomInt, randomUUID } from 'node:crypto';
import { expect, type APIRequestContext } from '@playwright/test';
import { requireIsolation, verifiedQaPostgres } from './require-isolation';

// Completed assignments still reserve their scheduled time. Each run owns its
// employee so we can repeat the test without rewriting attendance or cash history.
export async function createShiftStaff(request: APIRequestContext, adminToken: string) {
  const database = verifiedQaPostgres();
  const username = 'qa_shift_' + randomUUID().replaceAll('-', '').slice(0, 16);
  const email = username + '@example.invalid';
  const password = randomUUID();
  const created = await request.post(process.env.E2E_QA_API + '/api/user', {
    headers: { Authorization: 'Bearer ' + adminToken },
    data: {
      username, password, email, type: 'STAFF', fullName: 'QA Cashier',
      phone: '09' + randomInt(10_000_000, 100_000_000),
    },
  });
  expect(created.status()).toBe(201);
  const { data: employeeId } = await created.json();
  expect(Number.isSafeInteger(employeeId) && employeeId > 0).toBe(true);

  // The isolated compose network has no email delivery. Complete the fixture
  // only for the newly created QA account, then sign in through the normal UI/API.
  const activated = execFileSync('docker', [
    'exec', '-i', database, 'psql', '-XAtq', '-U', 'hotel_qa', '-d', 'hotel_qa',
    '-v', 'ON_ERROR_STOP=1', '-v', 'employee=' + employeeId, '-v', 'login=' + username, '-v', 'email=' + email,
  ], {
    encoding: 'utf8',
    input: `UPDATE users SET status = 'ACTIVE', email_verified = TRUE,
                  verification_code = NULL, verification_expires_at = NULL
            WHERE id = :'employee'::bigint AND username = :'login' AND email = :'email'
              AND type = 'STAFF' AND status = 'PENDING_VERIFICATION'
            RETURNING id;`,
  });
  expect(activated.trim()).toBe(String(employeeId));
  return { username, password };
}

export async function openStaffShift(request: APIRequestContext, adminToken: string, staffToken: string) {
  requireIsolation();
  const api = process.env.E2E_QA_API!;
  const staffHeaders = { Authorization: `Bearer ${staffToken}` };
  const profile = await request.get(`${api}/api/user/me`, { headers: staffHeaders });
  expect(profile.status()).toBe(200);
  const profileBody = await profile.json();
  const employeeId = (profileBody.data ?? profileBody).id;
  expect(employeeId).toBeTruthy();
  const hotelTime = (offset: number) => new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Ho_Chi_Minh', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
  }).format(new Date(Date.now() + offset));
  const start = hotelTime(0);
  const workDate = start.slice(0, 10);
  const startTime = start.slice(11);
  const endTime = hotelTime(2 * 60 * 60 * 1000).slice(11);
  const post = async (path: string, data: object, token = adminToken) => {
    const response = await request.post(`${api}${path}`, {
      headers: { Authorization: `Bearer ${token}`, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(response.status(), await response.text()).toBe(200);
    return (await response.json()).data;
  };
  const template = await post('/api/work-schedules/templates', {
    code: `QA_${randomUUID().slice(0, 8)}`, name: 'Isolated cashier QA',
    startTime, endTime, checkInEarlyMinutes: 30, lateToleranceMinutes: 30,
    color: '#123456', sortOrder: 99, active: true,
  });
  await post('/api/work-schedules/daily-shifts', {
    shiftTemplateId: template.id, workDate, shiftName: 'Isolated cashier QA',
    startTime, endTime, requiredStaff: 1, registrationOpen: false,
    assignmentPolicy: 'ADMIN_ONLY', checkInEarlyMinutes: 30, lateToleranceMinutes: 30,
    color: '#123456', note: 'Synthetic QA shift',
  });
  const assignment = await post('/api/work-schedules/assignments', {
    employeeId, shiftTemplateId: template.id, workDate, note: 'Synthetic QA assignment',
  });
  await post(`/api/work-schedules/assignments/${assignment.id}/check-in`, { note: 'QA attendance' }, staffToken);
  const current = await request.get(`${api}/api/accounting/cashier-shifts/current`, { headers: staffHeaders });
  expect(current.status()).toBe(200);
  const cashierShift = (await current.json()).data;
  expect(cashierShift.status).toBe('OPEN');
  const close = async (currentToken = staffToken) => {
    const closingHeaders = { Authorization: `Bearer ${currentToken}` };
    await post(`/api/work-schedules/assignments/${assignment.id}/check-out`, { note: 'QA verification completed' }, currentToken);
    const closed = await request.get(`${api}/api/accounting/cashier-shifts/current`, { headers: closingHeaders });
    expect(closed.status()).toBe(200);
    expect((await closed.json()).data ?? null).toBeNull();
    const shift = await request.get(`${api}/api/accounting/cashier-shifts/${cashierShift.id}`, { headers: closingHeaders });
    expect(shift.status()).toBe(200);
    expect((await shift.json()).data.status).toBe('CLOSED');
  };
  return Object.assign(close, { assignmentId: assignment.id as number, shiftId: cashierShift.id as number });
}
