import { feeQuote } from "../qa/fee-quote";
import { createShiftStaff, openStaffShift } from "../qa/staff-shift";
import { randomUUID } from "node:crypto";
import { execFileSync } from "node:child_process";
import { expect, test, type APIRequestContext } from "@playwright/test";
import { requireIsolation, verifiedQaPostgres } from "../qa/require-isolation";
import { roomSnapshots, type OccupiedSlot, createFolioStay, qaData, type QaRoom } from "../qa/room-folio-stay";
import { orderedQaRooms } from "../qa/fixture-rooms";
import { openDesk } from "../stability/settlement";
import { settleThroughSignedWebhook, deliverSignedWebhook, sePayTransactionDate } from "../qa/sepay-fixture";

type Quote = {paymentRevision: string; total: number; cashDue: number};
type BankPayment = {transactionId: string; expectedAmount: number; transferContent: string; transactionReference: string; expiresAtUtc: string};
type Options = {occupied: OccupiedSlot[]; services: {id: number; quantity: number; amount: number}[]; collection: {id: number; cash: number; qr: number; pendingAmount: number | null} | null};
type Folio = {number: string; cashCollected: number; qrCollected: number; allocatedPayment: number};
type Invoice = {totalAmount: number; balanceAmount: number; netPaidAmount: number; grossPaidAmount: number;
  completedRefundAmount: number; roomFolios: Folio[]; separatelySettledAmount: number;
  payments: {transactionId: string; receivedAmount?: number; amount: number}[]};

async function desk(request: APIRequestContext, username = "admin", password = "123456") {
  requireIsolation();
  const api = process.env.E2E_QA_API!;
  const login = await qaData<{accessToken: string}>(await request.post(api + "/auth/login", {data: {username, password}}));
  return connectedDesk(request, login.accessToken);
}
function connectedDesk(request: APIRequestContext, token: string) {
  const api = process.env.E2E_QA_API!;
  const headers = {Authorization: "Bearer " + token};
  const write = (method: "POST" | "PATCH" | "PUT", path: string, data: unknown) =>
    request.fetch(api + path, {method, data, headers: {...headers, "Idempotency-Key": randomUUID()}});
  return {
    token,
    read: <T>(path: string) => request.get(api + path, {headers}).then(r => qaData<T>(r)),
    post: (path: string, data: unknown) => write("POST", path, data),
    patch: (path: string, data: unknown) => write("PATCH", path, data),
    put: (path: string, data: unknown) => write("PUT", path, data),
  };
}

async function folioStay(request: APIRequestContext, name: string, hours = 1, count = 2, paid = 0, rate?: number) {
  const api = await desk(request);
  const available = await api.read<QaRoom[]>("/api/rooms/search?status=AVAILABLE&cleaningStatus=CLEAN");
  const rooms = orderedQaRooms(available).slice(0, count);
  expect(rooms).toHaveLength(count);
  const stay = await createFolioStay(api.post, rooms, name, paid, rate ?? false, hours);
  const path = "/api/reservations/" + stay.id;
  const folios = path + "/room-departures";
  const options = () => api.read<Options>(folios);
  const slots = (await options()).occupied;
  const ids = slots.map(r => r.id);
  const expectedRooms = roomSnapshots(slots);
  const selection = {services: [], additionalFee: 0, expectedRooms};
  const quote = (slotIds: number[]) => api.post(folios + "/quote", {slotIds, selection, billingMode: "SEPARATE"}).then(r => qaData<Quote>(r));
  const command = (q: Quote) => ({billingMode: "SEPARATE", selection, paymentRevision:q.paymentRevision, expectedTotal: q.total, cashReceived: 0});
  const reviewed = async (slotIds:number[], original:Quote, pick:unknown=selection) => {
    const current = await qaData<Quote>(await api.post(folios + "/quote", {slotIds,selection:pick,billingMode:"SEPARATE"}));
    expect(current.total).toBe(original.total);
    expect(current.cashDue).toBe(0);
    return command(current);
  };
  const tender = (slotIds: number[], q: Quote, provider: "SEPAY" | "CASH") =>
    ({slotIds, tender: {provider, selection, paymentRevision:q.paymentRevision, expectedTotal: q.total, expectedDue: q.cashDue}});
  async function cleanRooms() {
    for (const room of rooms) {
      expect(await api.read<QaRoom>("/api/rooms/" + room.id)).toMatchObject({status: "AVAILABLE", cleaningStatus: "DIRTY"});
      await qaData(await api.patch("/api/rooms/" + room.id + "/cleaning-status?cleaningStatus=CLEAN&expectedVersion=" + (await api.read<{version:number}>("/api/rooms/" + room.id)).version, null));
    }
  }
  async function closeAndClean() {
    const balance = await api.read<{outstandingAmount: number; paymentRevision: string}>(path + "/checkout-reconciliation");
    if (balance.outstandingAmount) await qaData(await api.post("/api/payments/cash", {bookingId: stay.id, purpose: "FINAL_PAYMENT", expectedAmount: balance.outstandingAmount, paymentRevision: balance.paymentRevision}));
    await qaData(await api.patch("/api/reservations/check-out/" + stay.id, {}));
    const bill = await api.read<Invoice>(path + "/invoice");
    expect(bill.balanceAmount).toBe(0);
    expect(bill.totalAmount).toBe(bill.netPaidAmount);
    await cleanRooms();
    return bill;
  }
  return {api, stay, path, folios, options, ids, expectedRooms, command, reviewed, quote, tender, closeAndClean, cleanRooms};
}

// Legacy bookings cannot be created by today's booking form. Seed their historical terms on the
// synthetic stay only. All cashier, refund, checkout and invoice operations go through the API.
function legacyTerms(stay: number, hours: number, price: number, tax: number, discount: number, fee: number) {
  requireIsolation();
  const terms = {stay, hours, price, tax, discount, fee};
  for (const value of Object.values(terms)) expect(Number.isSafeInteger(value) && value >= 0).toBe(true);
  const checked = execFileSync("docker", ["exec", "-i", verifiedQaPostgres(), "psql", "-XAtq", "-U", "hotel_qa", "-d", "hotel_qa", "-v", "ON_ERROR_STOP=1",
    ...Object.entries(terms).flatMap(([key, value]) => ["-v", key + "=" + value])], {input: `
    BEGIN;
    UPDATE reservation_room_types SET room_price=:price, subtotal=:price * quantity WHERE reservation_id=:stay;
    UPDATE reservations SET pricing_version='LEGACY_V1', check_in=clock.start_time, actual_check_in=clock.start_time,
        check_out=clock.start_time + :hours * interval '1 hour', discount_amount=:discount, tax_amount=:tax,
        checkout_additional_fee=:fee, early_checkout_adjustment=0, late_checkout_fee=0,
        total_amount=(SELECT SUM(subtotal) FROM reservation_room_types WHERE reservation_id=:stay) - :discount + :tax + :fee
    -- Reuse the persisted arrival (JDBC writes timestamps in UTC). Converting
    -- the server clock to local wall time here placed arrival seven hours ahead.
    FROM (SELECT actual_check_in - interval '15 minutes' AS start_time
          FROM reservations WHERE id=:stay AND status='CHECKED_IN') clock
    WHERE id=:stay AND status='CHECKED_IN';
    -- A missing arrival or a stay outside the first hour invalidates this fixture.
    SELECT count(*) FROM reservations WHERE id=:stay AND status='CHECKED_IN'
      AND (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - actual_check_in
          BETWEEN interval '15 minutes' AND interval '59 minutes';
    COMMIT;`});
  expect(checked.toString().trim(), "Legacy fixture must be in its first hour").toBe("1");
}

test("legacy discounted stay closes with a zero invoice and no unfunded refund", async ({request}) => {
  const d = await folioStay(request, "QA giá cũ giảm hết tiền phòng");
  legacyTerms(d.stay.id, 24, 330000, 0, 250000, 0);
  const ids = [d.ids[0]];
  const selection = {expectedRooms: d.expectedRooms, services: [], additionalFee: 0};
  const q = await qaData<Quote>(await d.api.post(d.folios + "/quote", {slotIds: ids, selection, billingMode: "GROUP"}));
  await qaData(await d.api.post(d.folios, {slotIds: ids, command: {...d.command(q), billingMode: "GROUP"}}));
  const bill = await d.closeAndClean();
  expect(bill.totalAmount).toBe(0);
  expect(bill.grossPaidAmount).toBe(0);
  expect(bill.completedRefundAmount).toBe(0);
});

test("first legacy folio uses the same tax-inclusive balance for quoting and collecting", async ({request}) => {
  const d = await folioStay(request, "QA phiếu đầu có thuế", 2, 2, 120000);
  legacyTerms(d.stay.id, 2, 110000, 20000, 0, 0);
  const selection = {expectedRooms: d.expectedRooms, services: [], additionalFee: 0, useCredit: 100000};
  const q = await qaData<Quote>(await d.api.post(d.folios + "/quote", {slotIds:d.ids, selection, billingMode:"SEPARATE"}));
  expect(q.cashDue).toBe(100000);
  const tender = {provider:"CASH", selection, paymentRevision:q.paymentRevision, expectedTotal:q.total, expectedDue:q.cashDue};
  await qaData(await d.api.post(d.folios + "/payments", {slotIds:d.ids,tender}));
  await qaData(await d.api.post(d.folios, {slotIds:d.ids, command:{...await d.reviewed(d.ids,q,selection),selection}}));
  const bill = await d.api.read<Invoice>(d.path + "/invoice");
  expect(bill.totalAmount).toBe(220000);
  expect(bill.balanceAmount).toBe(0);
  await d.cleanRooms();
});

test("cannot reduce the shared fee below allocated funds", async ({request}) => {
  const d = await folioStay(request, "QA bảo toàn phiếu đã tách", 1, 3);
  legacyTerms(d.stay.id, 1, 100000, 0, 250000, 100000);
  const first = [d.ids[0]];
  const quote = await d.quote(first);
  expect(quote.cashDue).toBe(100000);
  await qaData(await d.api.post(d.folios + "/payments", d.tender(first, quote, "CASH")));
  await qaData(await d.api.post(d.folios, {slotIds: first, command: await d.reviewed(first, quote)}));
  const checkout = "/api/reservations/check-out/" + d.stay.id;
  const before = await feeQuote(d.api.read, checkout);
  expect(before).toMatchObject({expectedTotalAmount: 150000, expectedAdditionalFee: 100000});
  const denied = await d.api.patch(checkout + "/additional-fee", {...before, additionalFee: 0,
    reasonCode: "QA_ADJUSTMENT", reason: "Kiểm tra giới hạn phiếu đã tách"});
  expect(denied.status()).toBe(400);
  expect(await feeQuote(d.api.read, checkout)).toEqual(before);
  expect((await d.api.read<{bookingId: number}[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id)).toEqual([]);
  const bill = await d.closeAndClean();
  expect(bill.totalAmount).toBe(150000);
  expect(bill.completedRefundAmount).toBe(0);
});

for (const separate of [false, true]) test("refunded folio keeps its net allocation after a new shared fee, separate=" + separate, async ({request}) => {
  const d = await folioStay(request, "QA đối trừ sau hoàn", 1, 3, 50000);
  legacyTerms(d.stay.id, 1, 100000, 0, 200000, 100000);
  const a = [d.ids[0]], b = [d.ids[1]];
  const selection = {services: [], additionalFee: 0, expectedRooms: d.expectedRooms, useCredit: 0};
  const quoteA = await qaData<Quote>(await d.api.post(d.folios + "/quote", {slotIds: a, selection, billingMode: "SEPARATE"}));
  expect(quoteA.cashDue).toBe(100000);
  await qaData(await d.api.post(d.folios + "/payments", {slotIds: a, tender: {...d.tender(a, quoteA, "CASH").tender, selection}}));
  await qaData(await d.api.post(d.folios, {slotIds: a, command: {...await d.reviewed(a, quoteA, selection), selection}}));
  const checkout = "/api/reservations/check-out/" + d.stay.id;
  const setFee = async (fee: number) => d.api.patch(checkout + "/additional-fee", { ...await feeQuote(d.api.read, checkout),additionalFee:fee, reasonCode:"QA_ADJUSTMENT", reason:"Điều chỉnh phụ phí chung trên QA"}).then(qaData);
  const balance = () => d.api.read(d.path + "/checkout-reconciliation");
  await expect(balance()).resolves.toMatchObject({requiredAmount: 200000, outstandingAmount: 50000});
  await setFee(0);
  await expect(balance()).resolves.toMatchObject({requiredAmount: 100000, outstandingAmount: 0});
  await qaData(await d.api.patch(checkout + "/refund", {refundChannel:"CASH_AT_COUNTER"}));
  const refunds = await d.api.read<{bookingId: number; refundId: string; refundVersion: number; amount: number}[]>("/api/payments/refunds/pending");
  const refund = refunds.find(r => r.bookingId === d.stay.id)!;
  expect(refund.amount).toBe(50000);
  expect((await d.api.patch(checkout, {})).ok()).toBe(false);
  await expect(balance()).resolves.toMatchObject({refundPending: true, reservedRefundAmount: 50000});
  await payClaim(request,d,50000,refund.refundId);
  await expect(balance()).resolves.toMatchObject({requiredAmount: 100000, outstandingAmount: 0, refundPending: false});
  if (!separate) await qaData(await d.api.post(d.folios, {slotIds:b,command:{...d.command(await qaData<Quote>(await d.api.post(d.folios+"/quote", {slotIds:b, billingMode:"GROUP",selection:{services:[],additionalFee:0,expectedRooms:d.expectedRooms}}))), expectedTotal:100000,billingMode:"GROUP"}}));
  await setFee(100000);
  await expect(balance()).resolves.toMatchObject({requiredAmount: 200000, outstandingAmount: 100000});
  if (separate) {
    const quoteB = await d.quote(b);
    // Half of A's tender was refunded. The group's original cash advance remains available.
    expect(quoteB).toMatchObject({total: 100000, cashDue: 50000, availableCredit: 50000});
    await qaData(await d.api.post(d.folios + "/payments", d.tender(b, quoteB, "CASH")));
    await qaData(await d.api.post(d.folios, {slotIds:b,command:await d.reviewed(b,quoteB)}));
  }
  await expect(balance()).resolves.toMatchObject({outstandingAmount: separate ? 50000 : 100000});
  await d.closeAndClean();
  const bill = await d.api.read<Invoice & {netSeparatelySettledAmount:number}>(d.path + "/invoice");
  expect(bill.totalAmount).toBe(200000);
  expect(bill.completedRefundAmount).toBe(50000);
  expect(bill.separatelySettledAmount).toBe(separate ? 200000 : 100000);
  expect(bill.netSeparatelySettledAmount).toBe(separate ? 150000 : 50000);
  expect(bill.grossPaidAmount).toBe(250000);
  expect(bill.netPaidAmount).toBe(200000);
});

test("the last-room preview separates folio payment from group debt at all desk widths", async ({request, page}, info) => {
  const d = await folioStay(request, "QA hiển thị nợ đoàn", 1, 3, 2500000, 1000000);
  const first = [d.ids[0]];
  await qaData(await d.api.post(d.folios, {slotIds: first, command: {...d.command(await d.quote(first)), billingMode: "GROUP"}}));
  const remaining = (await d.options()).occupied;
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
  await page.getByRole("button",{name:"Đối soát & trả phòng",exact:true}).click();
  await page.getByRole("tab",{name:"Theo căn"}).click();
  await page.getByRole("button",{name:"Trả nhóm căn",exact:true}).click();
  const dialog = page.getByRole("dialog", {name: "Trả từng căn"});
  for (const room of remaining) await dialog.getByRole("checkbox", {name: room.name, exact: true}).check();
  const warning = dialog.getByRole("status").filter({hasText: "Đoàn còn thiếu"});
  await expect(warning).toContainText("500.000");
  await expect(dialog.getByText("Phiếu này đã đủ tiền")).toBeVisible();
  for (const width of [1440, 768, 390]) {
    await page.setViewportSize({width, height: width === 390 ? 844 : 960});
    await warning.scrollIntoViewIfNeeded();
    await expect(warning).toBeInViewport();
    expect(await warning.evaluate(node => node.scrollWidth <= node.clientWidth)).toBe(true);
    await info.attach("group-balance-" + width, {body: await page.screenshot(), contentType: "image/png"});
  }
  await dialog.getByRole("button", {name: "Đóng", exact: true}).click();
  expect((await d.options()).occupied).toHaveLength(2);
  const invoice = await d.closeAndClean();
  expect(invoice.netPaidAmount).toBe(3000000);
});

test("a new shared fee invalidates a last-room quote without assigning the note to a room", async ({request}) => {
  const d = await folioStay(request, "QA thay đổi phụ phí", 1, 2, 2000000, 1000000);
  const paid = await d.quote(d.ids);
  expect(paid.cashDue).toBe(0);
  await qaData(await d.api.patch("/api/reservations/check-out/" + d.stay.id + "/additional-fee",
    { ...await feeQuote(d.api.read, "/api/reservations/check-out/" + d.stay.id),additionalFee: 100000, reasonCode: "CLEANING", reason: "Phụ phí ghi chú phòng 101"}));
  expect((await d.api.post(d.folios, {slotIds: d.ids, command: d.command(paid)})).status()).toBe(409);
  expect((await d.options()).occupied).toHaveLength(2);
  expect((await d.options()).collection).toBeNull();
  const fresh = await d.quote(d.ids);
  expect(fresh).toMatchObject({total: 2000000, cashDue: 0, remainingGroupDue: 100000});
  const invoice = await d.closeAndClean();
  expect(invoice.totalAmount).toBe(2100000);
});

for (const payFirst of [false, true]) test("last folio shows the remaining group debt, top up first=" + payFirst, async ({request}) => {
  const d = await folioStay(request, "QA nợ sau trả gộp", 1, 3, 2500000, 1000000);
  const first = [d.ids[0]];
  const q = await d.quote(first);
  expect(q.total).toBe(1000000);
  await qaData(await d.api.post(d.folios, {slotIds: first, command: {...d.command(q), billingMode: "GROUP"}}));
  const slots = d.ids.slice(1);
  const balance = () => d.api.read<{outstandingAmount: number; paymentRevision: string}>(d.path + "/checkout-reconciliation");
  const due = await balance();
  expect(due.outstandingAmount).toBe(500000);
  const open = await d.quote(slots);
  expect(open).toMatchObject({total: 2000000, cashDue: 0, remainingGroupDue: 500000});
  const collect = () => d.api.post("/api/payments/cash", {bookingId: d.stay.id, purpose: "FINAL_PAYMENT",
    expectedAmount: due.outstandingAmount, paymentRevision: due.paymentRevision});
  if (payFirst) {
    await qaData(await collect());
    expect((await d.options()).occupied).toHaveLength(2);
    expect((await d.api.post(d.folios, {slotIds: slots, command: d.command(open)})).status()).toBe(409);
  }
  const current = await d.quote(slots);
  expect(current).toMatchObject({cashDue: 0, remainingGroupDue: payFirst ? 0 : 500000});
  await qaData(await d.api.post(d.folios, {slotIds: slots, command: d.command(current)}));
  expect((await d.options()).occupied).toHaveLength(0);
  const checkout = "/api/reservations/check-out/" + d.stay.id;
  if (!payFirst) {
    expect((await balance()).outstandingAmount).toBe(500000);
    expect((await d.api.patch(checkout, {})).status()).toBe(402);
    const after = await balance();
    await qaData(await d.api.post("/api/payments/cash", {bookingId: d.stay.id, purpose: "FINAL_PAYMENT",
      expectedAmount: after.outstandingAmount, paymentRevision: after.paymentRevision}));
    await qaData(await d.api.patch(checkout, {}));
  }
  expect((await d.api.patch(checkout, {})).status()).toBe(400);
  const invoice = await d.api.read<Invoice>(d.path + "/invoice");
  expect(invoice).toMatchObject({totalAmount: 3000000, netPaidAmount: 3000000, balanceAmount: 0, separatelySettledAmount: 2000000});
  expect(invoice.payments).toHaveLength(2);
  await d.cleanRooms();
});

test("concurrent cash requests post once; closing a paid draft transfers its exact credit to the shared bill", async ({request}) => {
  const d = await folioStay(request, "QA thu tiền đồng thời");
  const q = await d.quote(d.ids);
  const cash = d.tender(d.ids, q, "CASH");
  const outside = await createShiftStaff(request, d.api.token);
  const offDuty = await desk(request, outside.username, outside.password);
  const unpaidShift = await offDuty.post(d.folios + "/payments", cash);
  expect(unpaidShift.status()).toBe(409);
  expect((await d.options()).collection).toBeNull();

  const payments = await Promise.all([d.api.post(d.folios + "/payments", cash), d.api.post(d.folios + "/payments", cash)]);
  expect(payments.map(r => r.status()).sort()).toEqual([200, 400]);
  const active = (await d.options()).collection!;
  expect(active.cash).toBe(q.total);
  const commonCheckout = "/api/reservations/check-out/" + d.stay.id;
  expect((await d.api.patch(commonCheckout, {})).status()).toBe(400);
  expect((await d.options()).occupied).toHaveLength(2);
  const release = d.folios + "/payments/" + active.id + "/release";
  expect((await d.api.post(release, {expectedReceived: 0})).status()).toBe(400);
  await qaData(await d.api.post(release, {expectedReceived: q.total}));
  expect((await d.options()).collection).toBeNull();
  await qaData(await d.api.patch(commonCheckout + "/additional-fee", { ...await feeQuote(d.api.read, commonCheckout),additionalFee: 10000, reasonCode: "CLEANING", reason: "Phụ phí được ghi sau khi đóng phiếu thử"}));
  const invoice = await d.closeAndClean();
  expect(invoice.separatelySettledAmount).toBe(0);
  expect(invoice.totalAmount).toBe(q.total + 10000);
  expect(invoice.payments).toHaveLength(2);
});

test("paid folio follows the stay after a transfer, never the new occupant of the old room", async ({request}) => {
  const d = await folioStay(request, "QA đổi căn sau thu");
  const slotIds = [d.ids[0]];
  const before = await d.quote(slotIds);
  await qaData(await d.api.post(d.folios + "/payments", d.tender(slotIds, before, "CASH")));
  const paid = await d.quote(slotIds);
  expect(paid.cashDue).toBe(0);
  const original = (await d.options()).occupied[0];
  const room = (id: number) => d.api.read<QaRoom & {version: number}>("/api/rooms/" + id);
  const source = await room(original.roomId);
  const target = orderedQaRooms(await d.api.read<QaRoom[]>("/api/rooms/search?status=AVAILABLE&cleaningStatus=CLEAN"))
    .find(r => r.roomTypeId === source.roomTypeId)!;
  await qaData(await d.api.patch("/api/rooms/" + source.id + "/transfer?expectedVersion=" + source.version
    + "&targetVersion=" + (await room(target.id)).version, {targetRoomId: target.id}));
  const clean = async (id: number) => {
    const current = await room(id);
    expect(current).toMatchObject({status: "AVAILABLE", cleaningStatus: "DIRTY"});
    await qaData(await d.api.patch("/api/rooms/" + id + "/cleaning-status?cleaningStatus=CLEAN&expectedVersion=" + current.version, null));
  };
  await clean(source.id);
  const other = await createFolioStay(d.api.post, [source], "QA nhận lại phòng");
  const otherBalance = () => d.api.read<{outstandingAmount: number; paymentRevision: string}>(
    "/api/reservations/" + other.id + "/checkout-reconciliation");
  const due = await otherBalance();
  const reassigned = await room(source.id);
  expect(reassigned.status).toBe("CHECKED_IN");
  expect((await d.api.post(d.folios, {slotIds, command: d.command(paid)})).status()).toBe(409);
  const moved = await d.options();
  expect(moved.occupied[0]).toMatchObject({id: original.id, roomId: target.id});
  expect(moved.collection?.cash).toBe(before.cashDue);
  const selection = {...d.command(paid).selection, expectedRooms: roomSnapshots(moved.occupied)};
  const input = {slotIds, billingMode: "SEPARATE", selection};
  expect((await d.api.post(d.folios + "/quote", {...input, slotIds: [d.ids[1]]})).status()).toBe(400);
  expect((await d.api.post(d.folios + "/quote", {...input, selection: {...selection, useCredit: 1}})).status()).toBe(400);
  const fresh = await qaData<Quote>(await d.api.post(d.folios + "/quote", input));
  expect(fresh.cashDue).toBe(0);
  const command = {...d.command(fresh), selection};
  const folio = await qaData<Folio>(await d.api.post(d.folios, {slotIds, command}));
  expect(folio.cashCollected).toBe(before.cashDue);
  expect((await d.api.post(d.folios, {slotIds, command})).status()).toBe(400);
  expect((await d.options()).collection).toBeNull();
  expect(await room(source.id)).toMatchObject({status: "CHECKED_IN", version: reassigned.version});
  expect(await otherBalance()).toMatchObject({outstandingAmount: due.outstandingAmount, paymentRevision: due.paymentRevision});
  await qaData(await d.api.post("/api/payments/cash", {bookingId: other.id, purpose: "FINAL_PAYMENT",
    expectedAmount: due.outstandingAmount, paymentRevision: due.paymentRevision}));
  await qaData(await d.api.patch("/api/reservations/check-out/" + other.id, {}));
  await clean(target.id);
  const invoice = await d.closeAndClean();
  expect(invoice.payments).toHaveLength(2);
  expect(invoice.separatelySettledAmount).toBe(before.cashDue);
});

for (const scenario of ["underpaid", "overpaid", "cancelled QR paid later", "expired QR paid later"] as const) {
  test("separate folio and invoice reconcile after bank transfer is " + scenario, async ({request}) => {
    test.setTimeout(150_000);
    const d = await folioStay(request, "QA đối soát " + scenario);
    const ids = [d.ids[0]];
    const q = await d.quote(ids);
    const tender = d.tender(ids, q, "SEPAY");
    const [first, second] = await Promise.all([d.api.post(d.folios + "/payments", tender), d.api.post(d.folios + "/payments", tender)]);
    const payment = await qaData<BankPayment>(first);
    expect((await qaData<BankPayment>(second)).transactionId).toBe(payment.transactionId);
    const excess = scenario === "overpaid";
    const cancelled = scenario === "cancelled QR paid later";
    if (cancelled) expect((await d.api.post("/api/payments/result/" + payment.transactionId + "/abandon", {})).status()).toBe(204);
    let transferDate: string | undefined;
    if (scenario === "expired QR paid later") {
      await expect.poll(async () => (await d.api.read<{status: string}>("/api/payments/" + payment.transactionId)).status,
        {timeout: 110_000, intervals: [3000]}).toBe("CANCELLED");
      // SePay timestamps have whole seconds. Cancellation can happen within the
      // expiry second, when the signed transfer would still look on time.
      const expiresAt = Date.parse(payment.expiresAtUtc);
      expect(Number.isFinite(expiresAt)).toBe(true);
      await expect.poll(() => {
        transferDate = sePayTransactionDate();
        return Date.parse(transferDate.replace(" ", "T") + "+07:00");
      }, {timeout: 5000, intervals: [100]}).toBeGreaterThan(expiresAt);
    }
    const transferred = q.cashDue + (excess ? 10000 : scenario === "underpaid" ? -10000 : 0);
    await settleThroughSignedWebhook(request, payment, 301, transferred, transferDate);
    const refunds = await d.api.read<{bookingId: number; refundId: string; refundCode: string; amount: number}[]>("/api/payments/refunds/pending");
    const relevant = refunds.filter(r => r.bookingId === d.stay.id);
    expect(relevant).toHaveLength(1);
    const refund = relevant[0];
    expect(refund.amount).toBe(excess ? 10000 : transferred);
    const checkout = {slotIds: ids, command: d.command(q)};
    expect((await d.api.post(d.folios, checkout)).status()).toBe(400);
    expect((await d.options()).occupied).toHaveLength(2);
    await qaData(await d.api.put("/api/payments/refunds/" + refund.refundId + "/recipient",
      {bankCode: "TPB", bankName: "TPBank", accountNumber: "1234567890", accountHolderName: "QA HOTEL"}));
    await deliverSignedWebhook(request, {id: Date.now() + 303, gateway: "TPBank", transactionDate: sePayTransactionDate(),
      accountNumber: process.env.QA_MERCHANT_BANK_ACCOUNT, content: "HOAN " + refund.refundCode, transferType: "out",
      transferAmount: refund.amount, accumulated: 0, referenceCode: "QA-FOLIO-OUT-" + randomUUID()});
    const updated = await d.quote(ids);
    expect(updated.cashDue).toBe(excess ? 0 : q.cashDue);
    if (updated.cashDue) await qaData(await d.api.post(d.folios + "/payments", d.tender(ids, updated, "CASH")));
    expect((await d.api.post(d.folios,checkout)).status()).toBe(409);
    const paid = await qaData<Folio>(await d.api.post(d.folios, {slotIds:ids,command:await d.reviewed(ids,q)}));
    expect(paid.qrCollected).toBe(excess ? q.cashDue : 0);
    expect(paid.cashCollected).toBe(excess ? 0 : q.cashDue);
    const invoice = await d.closeAndClean();
    expect(invoice.roomFolios).toHaveLength(1);
    expect(invoice.separatelySettledAmount).toBe(q.total);
    expect(invoice.completedRefundAmount).toBe(refund.amount);
    expect(invoice.grossPaidAmount - invoice.completedRefundAmount).toBe(invoice.totalAmount);
    expect(invoice.payments.find(p => p.transactionId === payment.transactionId)?.receivedAmount).toBe(transferred);
  });
}

for (const sameAccount of [false, true]) test("refund recipient belongs to one folio even when the next guest uses the same bank, shared=" + sameAccount, async ({request}) => {
  const d = await folioStay(request, "QA hai người nhận", 1, 3);
  type Refund = {bookingId: number; refundId: string; refundCode: string; refundVersion: number;
    amount: number; status: string; recipientRequired: boolean; recipientAccountMasked?: string};
  const pending = async () => (await d.api.read<Refund[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id);
  const issued: string[] = [];
  for (const [index, id] of d.ids.slice(0, 2).entries()) {
    const slots = [id];
    const q = await d.quote(slots);
    const qr = await qaData<BankPayment>(await d.api.post(d.folios + "/payments", d.tender(slots, q, "SEPAY")));
    await settleThroughSignedWebhook(request, qr, 501 + index, q.cashDue + 100000);
    const refunds = await pending();
    expect(refunds).toHaveLength(1);
    const refund = refunds[0];
    expect(refund.amount).toBe(100000);
    expect(refund.status).toBe("AWAITING_CUSTOMER_INFO");
    expect(refund.recipientRequired).toBe(true);
    expect(refund.recipientAccountMasked).toBeFalsy();
    const begin = (version: number) => d.api.post("/api/reservation-operations/refunds/" + refund.refundId + "/begin", {version});
    expect((await begin(refund.refundVersion)).status()).toBe(400);
    const recipient = "/api/payments/refunds/" + refund.refundId + "/recipient";
    const person = index === 0 || sameAccount ? {accountNumber: "0000000101", accountHolderName: "QA A"}
      : {accountNumber: "0000000202", accountHolderName: "QA B"};
    const bank = {bankCode: "TPB", bankName: "TPBank", ...person};
    await qaData(await d.api.put(recipient, bank));
    expect((await begin(refund.refundVersion)).status()).toBe(409);
    const details = await qaData<{recipientId: string; refundQrCodeUrl: string}>(await begin((await pending())[0].refundVersion));
    expect(details).toMatchObject(person);
    expect(issued).not.toContain(details.recipientId);
    issued.push(details.recipientId);
    const params = new URL(details.refundQrCodeUrl).searchParams;
    expect(params.get("acc")).toBe(person.accountNumber);
    expect(params.get("amount")).toBe("100000");
    expect(params.get("des")).toContain(refund.refundCode);
    expect((await d.api.put(recipient, {...bank, accountNumber: "0000000303"})).status()).toBe(400);
    const out = {id: Date.now() + 504, gateway: "TPBank", transactionDate: sePayTransactionDate(),
      accountNumber: process.env.QA_MERCHANT_BANK_ACCOUNT, content: "HOAN " + refund.refundCode, transferType: "out",
      transferAmount: refund.amount, accumulated: 0, referenceCode: "QA-FOLIO-OUT-" + randomUUID()};
    await deliverSignedWebhook(request, out);
    await deliverSignedWebhook(request, out);
    expect(await pending()).toHaveLength(0);
    const paid = await qaData<Folio>(await d.api.post(d.folios, {slotIds: slots, command: await d.reviewed(slots, q)}));
    expect(paid.qrCollected).toBe(q.cashDue);
  }
  const invoice = await d.closeAndClean();
  expect(invoice.completedRefundAmount).toBe(200000);
  expect(invoice.roomFolios).toHaveLength(2);
  expect(invoice.grossPaidAmount - invoice.completedRefundAmount).toBe(invoice.totalAmount);
});

test("on-time transfer delivered after expiry settles the open folio once at its displayed QR amount", async ({request}) => {
  test.setTimeout(140_000);
  const d = await folioStay(request, "QA thông báo chuyển khoản đến muộn");
  const ids = [d.ids[0]];
  const q = await d.quote(ids);
  const pay = await qaData<BankPayment>(await d.api.post(d.folios + "/payments", d.tender(ids, q, "SEPAY")));
  const transferDate = sePayTransactionDate();
  expect((await d.options()).collection?.pendingAmount).toBe(pay.expectedAmount);
  const changed = {...q, cashDue: q.cashDue + 20000, total: q.total + 20000};
  expect((await d.api.post(d.folios + "/payments", d.tender(ids, changed, "SEPAY"))).status()).toBe(400);
  await expect.poll(async () => (await d.api.read<{status: string}>("/api/payments/" + pay.transactionId)).status,
    {timeout: 110_000, intervals: [3000]}).toBe("CANCELLED");
  await settleThroughSignedWebhook(request, pay, 401, pay.expectedAmount, transferDate);
  expect((await d.quote(ids)).cashDue).toBe(0);
  const folio = await qaData<Folio>(await d.api.post(d.folios, {slotIds: ids, command: await d.reviewed(ids,q)}));
  expect(folio.qrCollected).toBe(pay.expectedAmount);
  expect((await d.closeAndClean()).completedRefundAmount).toBe(0);
});

for (const newestFirst of [false, true]) test("two expired QRs settle the same room once, newest callback first=" + newestFirst, async ({request}) => {
  test.setTimeout(250_000);
  const d = await folioStay(request, "QA hai QR hết hạn");
  const ids = [d.ids[0]];
  const quote = await d.quote(ids);
  async function expiredQr() {
    const payment = await qaData<BankPayment>(await d.api.post(d.folios + "/payments", d.tender(ids, quote, "SEPAY")));
    const transferredAt = sePayTransactionDate();
    await expect.poll(async () => (await d.api.read<{status:string}>("/api/payments/" + payment.transactionId)).status,
      {timeout: 110_000, intervals: [3000]}).toBe("CANCELLED");
    return {payment, transferredAt};
  }
  const first = await expiredQr(), second = await expiredQr();
  expect(first.payment.transactionId).not.toBe(second.payment.transactionId);
  for (const event of newestFirst ? [second, first] : [first, second]) {
    await settleThroughSignedWebhook(request, event.payment, event === first ? 501 : 502, quote.cashDue, event.transferredAt);
  }
  const accepted = (p: BankPayment) => d.api.read<{acceptedAmount:number}>("/api/payments/" + p.transactionId);
  expect((await accepted(first.payment)).acceptedAmount).toBe(0);
  expect((await accepted(second.payment)).acceptedAmount).toBe(quote.cashDue);
  const pending = await d.api.read<{bookingId:number; refundId:string; refundCode:string; amount:number}[]>("/api/payments/refunds/pending");
  const rows = pending.filter(refund => refund.bookingId === d.stay.id);
  expect(rows).toHaveLength(1);
  const refund = rows[0];
  expect(refund.amount).toBe(quote.cashDue);
  await qaData(await d.api.put("/api/payments/refunds/" + refund.refundId + "/recipient",
    {bankCode:"TPB", bankName:"TPBank", accountNumber:"1234567890", accountHolderName:"QA HOTEL"}));
  await deliverSignedWebhook(request, {id:Date.now() + 504, gateway:"TPBank", transactionDate:sePayTransactionDate(),
    accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT, content:"HOAN " + refund.refundCode, transferType:"out",
    transferAmount:refund.amount, accumulated:0, referenceCode:"QA-FOLIO-OUT-" + randomUUID()});
  expect((await d.quote(ids)).cashDue).toBe(0);
  const receipt = await qaData<Folio>(await d.api.post(d.folios, {slotIds:ids, command:await d.reviewed(ids,quote)}));
  expect(receipt.qrCollected).toBe(quote.cashDue);
  expect((await d.closeAndClean()).completedRefundAmount).toBe(quote.cashDue);
});

test("new per-guest services default to guests still in house after a room leaves", async ({request}) => {
  const d = await folioStay(request, "QA số khách dùng dịch vụ sau trả căn");
  const ids = [d.ids[0]];
  const q = await d.quote(ids);
  await qaData(await d.api.post(d.folios, {slotIds: ids, command: {...d.command(q), billingMode: "GROUP"}}));
  const stay = await d.api.read<{guestCount: number; inHouseGuestCount: number}>(d.path);
  expect(stay.guestCount).toBe(2);
  expect(stay.inHouseGuestCount).toBe(1);
  const catalog = await d.api.read<{id: number; pricingUnit: string}[]>("/api/add-on-services?flow=IN_STAY");
  const serviceId = catalog.find(service => service.pricingUnit === "PER_GUEST")!.id;
  expect((await d.api.post(d.path + "/services", {serviceId, quantity: 2})).status()).toBe(400);
  const order = await qaData<{id: number; quantity: number; unitPrice: number; totalPrice: number}>(await d.api.post(d.path + "/services", {serviceId}));
  expect(order.quantity).toBe(1);
  expect(order.totalPrice).toBe(order.unitPrice);
  for (const status of ["CONFIRMED", "FULFILLED"]) await qaData(await d.api.patch(d.path + "/services/" + order.id + "/status", {status}));
  const bill = await d.closeAndClean();
  expect(bill.netPaidAmount).toBe(bill.totalAmount);
});

test("per-cycle service can be split one billed unit at a time across a room folio and the shared invoice", async ({request}) => {
  const d = await folioStay(request, "QA dịch vụ tính theo gói", 50);
  const catalog = await d.api.read<{id: number; pricingUnit: string}[]>("/api/add-on-services?flow=IN_STAY");
  const item = catalog.find(s => s.pricingUnit === "PER_PACKAGE_CYCLE")!;
  expect(item).toBeDefined();
  const order = await qaData<{id: number; unitPrice: number; billableQuantity: number; totalPrice: number}>(
    await d.api.post(d.path + "/services", {serviceId: item.id, quantity: 1}));
  expect(order.billableQuantity).toBeGreaterThan(1);
  for (const status of ["CONFIRMED", "FULFILLED"]) await qaData(await d.api.patch(d.path + "/services/" + order.id + "/status", {status}));
  const slotIds = [d.ids[0]];
  const selection = {expectedRooms: d.expectedRooms, services: [{orderId: order.id, quantity: 1}], additionalFee: 0};
  const q = await qaData<Quote & {serviceCharge: number}>(await d.api.post(d.folios + "/quote", {slotIds, selection, billingMode: "SEPARATE"}));
  expect(q.serviceCharge).toBe(order.unitPrice);
  await qaData(await d.api.post(d.folios + "/payments", {slotIds, tender: {...d.tender(slotIds, q, "CASH").tender, selection}}));
  await qaData(await d.api.post(d.folios, {slotIds, command: {...await d.reviewed(slotIds,q,selection), selection}}));
  expect((await d.options()).services.find(s => s.id === order.id)).toMatchObject({quantity: order.billableQuantity - 1, amount: order.totalPrice - order.unitPrice});
  const invoice = await d.closeAndClean();
  expect(invoice.separatelySettledAmount).toBe(q.total);
});

// A room receipt belongs to the stay slot. Amounts below are independent fixture
// expectations, never computed from the server's payment recommendations.
type StayView = {
  operator: string; shiftId: number | null; revision: string;
  total: number; gross: number; net: number; due: number; surplus: number; difference: number;
  free: number; held: number; shared: number; blocked: boolean;
  rooms: {slotId:number; name:string; cost:number; paid:number; reserved:number; maximum:number;
    due:number; surplus:number; blocked:boolean; revision:string; guests:{id:number; name:string}[]}[];
};
type StayResult = {transactionId?:string; folioNumber?:string; refundIds?:string[]};
function counter(d: Awaited<ReturnType<typeof folioStay>>) {
  const url = d.folios + "/settlement";
  const read = () => d.api.read<StayView>(url);
  const body = (v:StayView, index:number, action:string, fields:Record<string,unknown> = {}) => {
    const s = v.rooms[index];
    return {slotId:s?.slotId, revision:s?.revision ?? v.revision, operator:v.operator, shiftId:v.shiftId, action, ...fields};
  };
  const send = (v:StayView, index:number, action:string, fields?:Record<string,unknown>) =>
    d.api.post(url,body(v,index,action,fields)).then(r=>qaData<StayResult>(r));
  const pay = (v:StayView, index:number, action:"CASH"|"SEPAY", amount:number, useShared=0) =>
    send(v,index,action,{amount,useShared,payerId:v.rooms[Math.max(0,index)].guests[0].id});
  return {url,read,body,send,pay};
}

test("BAA baseline control: two occupied rooms and a whole payment",async({request})=>{
  const d=await folioStay(request,"QA BAA control",1,2,0,900000);
  expect(await d.quote([d.ids[0]])).toMatchObject({total:900000,cashDue:900000});
  expect(await d.api.read(d.path+"/checkout-reconciliation")).toMatchObject({outstandingAmount:1800000});
  const invoice=await d.closeAndClean();
  expect(invoice.netPaidAmount).toBe(1800000);
});

test("BAA T07 private surplus cannot settle another room without consent",async({request})=>{
  const d=await folioStay(request,"QA BAA T07",1,2,0,1000000);
  const c=counter(d);
  expect(await d.quote([d.ids[0]])).toMatchObject({total:1000000});
  const initial=await c.read();
  expect(initial).toMatchObject({total:2000000,free:0,due:2000000,net:0});
  await c.pay(initial,0,"CASH",1200000);
  await c.pay(await c.read(),1,"CASH",800000);
  const now=await c.read();
  expect(now).toMatchObject({gross:2000000,free:0,due:200000,surplus:200000,difference:0,
    rooms:[{paid:1200000,surplus:200000,due:0},{paid:800000,surplus:0,due:200000}]});
  expect((await d.options()).occupied).toHaveLength(2);
  expect((await d.api.patch("/api/reservations/check-out/"+d.stay.id,{})).ok()).toBe(false);
  const consent={amount:200000,payerId:initial.rooms[0].guests[0].id};
  expect((await d.api.post(c.url,c.body(now,0,"TRANSFER",consent))).ok()).toBe(false);
  const receipt=await d.api.read<{sources:{slotId:number;paymentId:string}[]}>(c.url);
  const paymentId=receipt.sources.find(p=>p.slotId===now.rooms[0].slotId)!.paymentId;
  await c.send(now,0,"TRANSFER",{...consent,paymentId,confirmed:true,transferConsent:"FINAL_SETTLER"});
  expect(await c.read()).toMatchObject({due:0,surplus:0,free:200000,gross:2000000,net:2000000});
  expect((await d.closeAndClean()).payments).toHaveLength(2);
});

for (const [mode,advance,remainder] of [
  ["SEPARATE",1400000,100000], ["GROUP",1400000,100000], ["SEPARATE",940000,40000],
] as const) test("HT01b consent "+mode+" "+advance,async({request})=>{
  const d=await folioStay(request,"QA HT01b",1,2,0,900000);
  const c=counter(d);
  await qaData(await d.api.patch("/api/reservations/check-out/"+d.stay.id+"/additional-fee",
    { ...await feeQuote(d.api.read, "/api/reservations/check-out/"+d.stay.id),additionalFee:100000,reasonCode:"QA_EXTRA_FEE",reason:"QA charge for second room"}));
  await c.send(await c.read(),1,"ALLOCATE",{services:[],fee:100000});
  const v=await c.read();
  expect(v.rooms.map(r=>r.cost)).toEqual([900000,1000000]);
  const payerId=v.rooms[0].guests[0].id, recipientId=v.rooms[1].guests[0].id;
  const common=await c.send(v,-1,"CASH",{amount:advance,payerId:recipientId});
  const privateReceipt=await c.pay(await c.read(),0,"CASH",1000000);
  const before=await c.read();
  const fields={amount:100000,payerId,paymentId:privateReceipt.transactionId,confirmed:true};
  expect((await d.api.post(c.url,c.body(before,0,"TRANSFER",fields))).ok()).toBe(false);
  expect(await c.read()).toMatchObject({shared:advance,revision:before.revision});
  await c.send(before,0,"TRANSFER",{...fields,transferConsent:"FINAL_SETTLER"});
  expect(await c.read()).toMatchObject({shared:advance+100000,gross:advance+1000000});
  await c.send(await c.read(),0,mode);
  const pending=await c.read();
  const personal={...fields,amount:remainder,channel:"CASH_AT_COUNTER"};
  expect((await d.api.post(c.url,c.body(pending,-1,"REFUND",personal))).ok()).toBe(false);
  expect((await d.api.post(c.url,c.body(pending,-1,"CLOSE"))).ok()).toBe(false);
  await c.send(pending,-1,"VERIFY_SETTLER",{recipientId,confirmed:true});
  const verified=await c.read();
  expect(verified).toMatchObject({finalSettler:{id:recipientId},due:0,refundable:{[fields.paymentId!]:remainder}});
  expect((await d.api.post(c.url,c.body(verified,-1,"REFUND",{...personal,recipientId:payerId}))).ok()).toBe(false);
  const refund=await c.send(verified,-1,"REFUND",{...personal,recipientId});
  expect(await c.read()).toMatchObject({claims:[{payerId,recipientId,amount:remainder}]});
  await payClaim(request,d,remainder,refund.refundIds![0]);
  if(advance>1000000){
    const own=await c.send(await c.read(),-1,"REFUND",{...personal,payerId:recipientId,
      paymentId:common.transactionId,amount:400000});
    await payClaim(request,d,400000,own.refundIds![0]);
  }
  expect(await c.read()).toMatchObject({net:1900000,due:0,surplus:0});
  await c.send(await c.read(),-1,"CLOSE");
  const split=mode==="SEPARATE"?900000:0;
  expect(await d.api.read<Invoice>(d.path+"/invoice")).toMatchObject({totalAmount:1900000,
    netPaidAmount:1900000,separatelySettledAmount:split,balanceAmount:0,completedRefundAmount:advance-900000});
  await d.cleanRooms();
});

for (const cancel of [true,false]) test("BAA T04c protect confirmed credit during QR, cancel="+cancel,async({request})=>{
  const d=await folioStay(request,"QA BAA T04c",1,2,0,1000000);
  const c=counter(d);
  await c.pay(await c.read(),-1,"CASH",1400000);
  const initial=await c.read();
  expect(initial).toMatchObject({free:1400000,rooms:[{reserved:0,maximum:1000000},{reserved:0}]});
  await c.send(initial,0,"RESERVE",{useShared:300000});
  const old=await c.read();
  const qr=await c.pay(old,0,"SEPAY",100000,900000);
  const payment=await d.api.read<BankPayment>("/api/payments/"+qr.transactionId);
  expect(payment.expectedAmount).toBe(100000);
  expect(await c.read()).toMatchObject({held:600000,free:500000,gross:1400000,rooms:[{reserved:300000},{maximum:500000}]});
  expect((await d.api.post(c.url,c.body(old,1,"RESERVE",{useShared:900000}))).ok()).toBe(false);
  if(cancel) {
    expect((await d.api.post("/api/payments/result/"+qr.transactionId+"/abandon",{})).status()).toBe(204);
    expect(await c.read()).toMatchObject({held:0,free:1100000,gross:1400000,rooms:[{reserved:300000},{}]});
  } else {
    await settleThroughSignedWebhook(request,payment,904,100000);
    expect(await c.read()).toMatchObject({held:0,free:500000,gross:1500000,rooms:[{reserved:900000,paid:100000},{}]});
    await c.send(await c.read(),0,"SEPARATE",{useShared:900000});
    expect(await c.read()).toMatchObject({free:500000,due:500000,total:1000000});
  }
  const invoice=await d.closeAndClean();
  expect(invoice.netPaidAmount).toBe(2000000);
  expect(invoice.separatelySettledAmount).toBe(cancel?0:1000000);
});

test("BAA Q7 stops grouped checkout until the extra dong is reconciled",async({request})=>{
  const d=await folioStay(request,"QA BAA Q7",1,2,0,1000000);
  const x=await d.api.read<{paymentRevision:string}>(d.path+"/checkout-reconciliation");
  const qr=await qaData<BankPayment>(await d.api.post("/api/payments/create",{bookingId:d.stay.id,
    purpose:"FINAL_PAYMENT",expectedAmount:2000000,paymentRevision:x.paymentRevision}));
  await settleThroughSignedWebhook(request,qr,8192,2000001);
  const slotIds=[d.ids[0]], selection={services:[],additionalFee:0,expectedRooms:d.expectedRooms};
  const group=async()=>{
    const q=await qaData<Quote>(await d.api.post(d.folios+"/quote",{slotIds,selection,billingMode:"GROUP"}));
    return d.api.post(d.folios,{slotIds,command:{...d.command(q),billingMode:"GROUP"}});
  };
  expect((await group()).status()).toBe(400);
  expect((await d.options()).occupied).toHaveLength(2);
  const claim=(await d.api.read<{bookingId:number;refundId:string;refundCode:string;amount:number}[]>("/api/payments/refunds/pending"))
    .find(r=>r.bookingId===d.stay.id)!;
  expect(claim.amount).toBe(1);
  await qaData(await d.api.put("/api/payments/refunds/"+claim.refundId+"/recipient",
    {bankCode:"TPB",bankName:"TPBank",accountNumber:"0123456789",accountHolderName:"QA HOTEL"}));
  expect((await group()).status()).toBe(400);
  const row = await getCash(d.api, d.stay.id);
  expect(row.verificationRequired).toBe(true);
  await blocked(await bankStart(d.api, row), /xác minh người nhận/);
  const verified = await qaData<Cash>(await checkOwner(d.api, row, "QA HOTEL", "QA HOTEL", {account:accountFor("QA HOTEL")}));
  await transferOne(request, d.api, verified, "QA HOTEL");
  await qaData(await group());
  expect(await d.closeAndClean()).toMatchObject({netPaidAmount:2000000,completedRefundAmount:1});
});

test("BAA room counter keeps the stay open after partial cash and shows group debt",async({request,page})=>{
  const d=await folioStay(request,"QA BAA UI",1,2,0,900000);
  const first=(await d.options()).occupied[0];
  const user = await createShiftStaff(request,d.api.token);
  const actor = await desk(request,user.username,user.password);
  const close = await openStaffShift(request,d.api.token,actor.token);
  try {
  await openDesk(page,"/dashboard/reservations?reservationCode="+d.stay.reservationCode,user);
  await page.getByRole("button",{name:"Đối soát & trả phòng",exact:true}).click();
  const sheet=page.getByTestId("checkout-modal");
  await expect(sheet.getByRole("tab",{name:"Toàn đơn"})).toHaveAttribute("aria-selected","true");
  await sheet.getByRole("tab",{name:"Theo căn"}).click();
  await sheet.getByRole("button",{name:"Xem căn "+first.name,exact:true}).click();
  await sheet.getByRole("button",{name:"Thu tiền mặt",exact:true}).click();
  const dialog=page.getByTestId("whole-stay-tender");
  await dialog.getByRole("button",{name:"50%",exact:true}).click();
  const amount=dialog.getByLabel("Số tiền muốn thu");
  await expect(amount).toHaveValue("450000");
  await amount.fill("427531");
  await amount.press("Enter");
  await expect(dialog).toBeVisible();
  await dialog.getByRole("button",{name:/Xác nhận đã thu 427.531/}).click();
  await expect(sheet.getByText(/Còn thiếu 472.469/).first()).toBeVisible();
  await expect(dialog).toBeHidden();
  const focusInCheckout = () => sheet.evaluate(el => el.contains(document.activeElement));
  await expect.poll(focusInCheckout).toBe(true);
  await page.keyboard.press("Tab");
  expect(await focusInCheckout()).toBe(true);
  expect(await counter(d).read()).toMatchObject({gross:427531,due:1372469,rooms:[{paid:427531},{}]});
  expect((await d.options()).occupied).toHaveLength(2);
  await sheet.getByRole("button",{name:"Trả căn "+first.name,exact:true}).click();
  await sheet.getByRole("button",{name:"Xác nhận trả căn "+first.name,exact:true}).click();
  await expect(sheet.getByText(/Đã trả gộp/).first()).toBeVisible();
  expect((await d.options()).occupied).toHaveLength(1);
  await sheet.getByRole("button",{name:"Trả hết",exact:true}).click();
  await expect(sheet.getByRole("tab",{name:"Toàn đơn"})).toHaveAttribute("aria-selected","true");
  await expect(sheet.getByText(/Toàn đơn còn thiếu 1.372.469/).first()).toBeVisible();
  const invoice=await d.closeAndClean();
  expect(invoice.separatelySettledAmount).toBe(0);
  expect(invoice.netPaidAmount).toBe(1800000);
  } finally {
    const fresh = await desk(request,user.username,user.password);
    await close(fresh.token);
  }
});

type BankClaim = {bookingId:number;refundId:string;refundVersion:number;amount:number;refundCode:string;refundChannel:string};
type FullView = StayView & {refundable:Record<string,number>;sources:{paymentId:string;payerId:number;slotId?:number;accepted:number;unmatched:number}[]};
async function payClaim(request:APIRequestContext,d:Awaited<ReturnType<typeof folioStay>>,amount:number,claimId?:string){
  const found=(await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).filter(r=>
    r.bookingId===d.stay.id && (!claimId||r.refundId===claimId));
  expect(found).toHaveLength(1);
  const claim=found[0] as Cash;
  expect(claim.amount).toBe(amount);
  if(claim.refundChannel==="CASH_AT_COUNTER"){
    const screen=randomUUID();
    let current=claim;
    if(claim.verificationRequired){
      expect(claim.receiptPayer).toBeTruthy();
      current=await qaData<Cash>(await checkOwner(d.api,claim,claim.receiptPayer,claim.receiptPayer));
    }
    const started=await qaData<Cash>(await start(d.api,current,screen));
    expect(started.mayHandOver).toBe(true);
    await qaData(await pay(d.api,started,screen));
  } else {
    expect(claim.refundChannel).toBe("MANUAL_BANK_TRANSFER");
    const receiver="QA HOTEL";
    const linked=await setAccount(d.api,claim,receiver);
    let memo="HOAN "+claim.refundCode;
    if(linked.verificationRequired){
      const approved=await qaData<Cash>(await checkOwner(d.api,linked,receiver,receiver,{account:accountFor(receiver)}));
      const details=await qaData<Manual>(await bankStart(d.api,approved));
      expect(details.verifiedReceiver).toBe(receiver);
      expect(details.refundQrCodeUrl).toBeTruthy();
      memo=details.transferContent;
    }
    await deliverSignedWebhook(request,{id:Date.now()+837,gateway:"TPBank",transactionDate:sePayTransactionDate(),
      accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,content:memo,transferType:"out",
      transferAmount:amount,accumulated:0,referenceCode:"QA-BAA-"+randomUUID()});
  }
}

for (const index of [-1,0]) for (const method of ["CASH","SEPAY"] as const) {
  for(const [amount,due,surplus] of [[450000,450000,0],[427531,472469,0],[900000,0,0],[1000000,0,100000]]){
    test("BAA matrix "+index+" "+method+" "+amount,async({request})=>{
      const d=await folioStay(request,"QA BAA amount",1,2,0,index===0?900000:450000);
      const c=counter(d);
      const v=await c.read();
      expect(v.free).toBe(0);
      expect(index===0?v.rooms[0].due:v.due).toBe(900000);
      const receipt=await c.pay(v,index,method,amount);
      if(method==="SEPAY"){
        expect(await c.read()).toMatchObject({gross:0,blocked:true,waiting:amount});
        const qr=await d.api.read<BankPayment>("/api/payments/"+receipt.transactionId);
        expect(qr.expectedAmount).toBe(amount);
        await settleThroughSignedWebhook(request,qr,241);
      }
      const paid=await c.read() as FullView;
      expect(paid).toMatchObject({gross:amount,net:amount,blocked:false});
      expect(index===0?paid.rooms[0]:paid).toMatchObject({due,surplus});
      expect((await d.options()).occupied).toHaveLength(2);
      expect(paid.sources).toHaveLength(1);
      expect(paid.sources[0].slotId??null).toBe(index===0?v.rooms[0].slotId:null);
      if(surplus){
        const result=await c.send(paid,index,"REFUND",{paymentId:receipt.transactionId,payerId:v.rooms[0].guests[0].id,
          amount:surplus,confirmed:true,channel:method==="CASH"?"CASH_AT_COUNTER":"MANUAL_BANK_TRANSFER"});
        expect(result.refundIds).toHaveLength(1);
        expect((await c.read()).blocked).toBeTruthy();
        await payClaim(request,d,surplus,result.refundIds![0]);
      }
      const bill=await d.closeAndClean();
      expect(bill.netPaidAmount).toBe(index===0?1800000:900000);
      expect(bill.completedRefundAmount).toBe(surplus);
      console.log("METRIC",JSON.stringify({id:d.stay.id,index,method,amount,due,surplus,net:bill.netPaidAmount}));
    });
  }
}

for(const index of [0,-1]){
  for(const [code,expected,incoming,accepted,outside] of [
    ["Q3",900000,1000000,900000,100000],["Q4",1000000,900000,0,900000],
    ["Q5",1000000,999999,0,999999],["Q6",1000000,1000001,1000000,1],["Q7",900000,900001,900000,1],
  ] as const){
    test("BAA mismatch "+index+" "+code,async({request,page})=>{
      const d=await folioStay(request,"QA BAA "+code,1,2,0,index===0?900000:450000);
      const c=counter(d);
      const v=await c.read();
      const receipt=await c.pay(v,index,"SEPAY",expected);
      const qr=await d.api.read<BankPayment>("/api/payments/"+receipt.transactionId);
      expect(qr.expectedAmount).toBe(expected);
      await settleThroughSignedWebhook(request,qr,1457,incoming);
      const pending=await c.read() as FullView;
      expect(pending).toMatchObject({blocked:true,gross:incoming,sources:[{accepted,unmatched:outside}]});
      expect((await d.api.post(c.url,c.body(pending,0,"GROUP"))).ok()).toBe(false);
      expect((await d.api.patch("/api/reservations/check-out/"+d.stay.id,{})).ok()).toBe(false);
      expect((await d.options()).occupied).toHaveLength(2);
      expect(pending.rooms[1].blocked).toBe(index<0);
      if (code === "Q3" || code === "Q6") {
        await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
        await page.getByRole("button", { name: "Đối soát & trả phòng", exact: true }).click();
        const sheet = page.getByTestId("checkout-modal");
        const panel = sheet.locator("b").filter({ hasText: "Đã nhận tiền · Chờ đối soát" }).locator("..");
        const checkSplit = async () => {
          await expect(panel).toBeVisible();
          const acceptedTotal = sheet.getByText("Tiền đã thu", {exact:true}).locator("..").locator("strong");
          expect((await acceptedTotal.innerText()).replace(/\D/g, "")).toBe(String(accepted));
          await expect(panel.getByText(/Chưa thu lại/)).toBeVisible();
          for (const [label, value] of [
            ["Thực nhận", incoming], ["Đã áp dụng", accepted], ["Cấn chi phí", 900000],
            ["Dư hợp lệ", code === "Q6" ? 100000 : 0], ["Ngoài lệnh", outside],
          ] as const) {
            const cell = panel.getByText(label, { exact: true }).locator("..").locator("strong");
            await expect(cell).toBeVisible();
            expect((await cell.innerText()).replace(/\D/g, "")).toBe(String(value));
          }
          await expect(sheet.getByRole("button", { name: "Hoàn tất trả phòng" })).toBeDisabled();
        };
        await checkSplit();
        await sheet.getByRole("tab", { name: "Theo căn" }).click();
        await sheet.getByRole("button", { name: "Trả hết", exact: true }).click();
        await checkSplit();
        expect((await c.read()).revision).toBe(pending.revision);
      }
      await payClaim(request,d,outside);
      const reconciled=await c.read();
      expect(reconciled).toMatchObject({blocked:false,gross:incoming,net:accepted,
        surplus:code==="Q6"?100000:0});
      if(code==="Q6"){
        const refund=await c.send(reconciled,index,"REFUND",{paymentId:receipt.transactionId,
          payerId:v.rooms[0].guests[0].id,amount:100000,confirmed:true,channel:"CASH_AT_COUNTER"});
        await payClaim(request,d,100000,refund.refundIds![0]);
      }
      await c.send(await c.read(),0,"GROUP");
      const bill=await d.closeAndClean();
      expect(bill.netPaidAmount).toBe(index===0?1800000:900000);
      console.log("METRIC",JSON.stringify({id:d.stay.id,index,code,expected,incoming,accepted,outside,net:bill.netPaidAmount}));
    });
  }
}

test("BAA final revalidates all rooms, with explicit close and replay",async({request})=>{
  const d=await folioStay(request,"QA BAA close",1,2,0,900000);
  const c=counter(d);
  const initial=await c.read();
  await c.pay(initial,-1,"CASH",1800000);
  const paid=await c.read();
  expect(paid).toMatchObject({gross:1800000,due:0,surplus:0,blocked:false});
  expect((await d.api.post(c.url,c.body(initial,-1,"CLOSE"))).ok()).toBe(false);
  expect((await d.options()).occupied).toHaveLength(2);
  const key=randomUUID();
  const apply=(data:unknown)=>request.post(process.env.E2E_QA_API+c.url,{data,
    headers:{Authorization:"Bearer "+d.api.token,"Idempotency-Key":key}});
  const body=c.body(paid,-1,"CLOSE");
  await qaData(await apply(body));
  await qaData(await apply(body));
  expect((await apply({...body,action:"CASH",amount:1})).ok()).toBe(false);
  expect(await d.api.read<Invoice>(d.path+"/invoice")).toMatchObject({totalAmount:1800000,netPaidAmount:1800000});
  await d.cleanRooms();
});

test("BAA allocated fees cannot be removed from the shared bill while still assigned",async({request})=>{
  const d=await folioStay(request,"QA BAA fee",1,2,0,900000);
  const c=counter(d);
  const fee=async (additionalFee:number)=>d.api.patch("/api/reservations/check-out/"+d.stay.id+"/additional-fee",
    { ...await feeQuote(d.api.read, "/api/reservations/check-out/"+d.stay.id),additionalFee,reasonCode:"QA_EXTRA_FEE",reason:"Phụ phí theo căn"});
  await qaData(await fee(200000));
  await c.send(await c.read(),0,"ALLOCATE",{services:[],fee:100000});
  await qaData(await fee(100000));
  const before=await c.read();
  expect(before).toMatchObject({total:1900000,rooms:[{cost:1000000},{cost:900000}]});
  expect((await fee(99999)).status()).toBe(400);
  expect(await c.read()).toMatchObject({revision:before.revision,total:1900000});
  await c.send(before,0,"ALLOCATE",{services:[],fee:0});
  await qaData(await fee(0));
  expect((await d.closeAndClean()).netPaidAmount).toBe(1800000);
});

test("Desk R24 an unpaid refund does not release capacity for independent cash", async ({request,page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const own = await c.pay(await c.read(), 0, "CASH", 1000000);
  const before = await c.read();
  const claim = await c.send(before, 0, "REFUND", {payerId:before.rooms[0].guests[0].id,
    paymentId:own.transactionId, amount:100000, confirmed:true, channel:"CASH_AT_COUNTER"});
  const v = await c.read();
  expect(v).toMatchObject({net:1000000, rooms:[{blocked:true},{blocked:false}]});
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  const sheet = page.getByTestId("checkout-modal");
  await sheet.getByRole("tab", {name:"Theo căn"}).click();
  await sheet.getByRole("button", {name:"Xem căn " + v.rooms[1].name}).click();
  await sheet.getByRole("button", {name:"Thu tiền mặt", exact:true}).click();
  const modal = page.getByTestId("whole-stay-tender");
  const field = modal.getByLabel("Số tiền muốn thu");
  await field.fill("9999000000");
  const confirm = modal.getByRole("button", {name:/Xác nhận đã thu/});
  expect.soft(await confirm.isDisabled()).toBe(true);
  const response = await d.api.post(c.url, c.body(v, 1, "CASH", {payerId:v.rooms[1].guests[0].id, amount:9999000000}));
  expect(response.status()).toBe(400);
  await field.fill("9998999999");
  await expect(confirm).toBeEnabled();
  await c.pay(v, 1, "CASH", 9998999999);
  await qaData(await d.api.patch("/api/payments/refund/" + claim.refundIds![0] + "/cancel", {reason:"QA chưa giao"}));
  expect(await c.read()).toMatchObject({net:9999999999, blocked:false, rooms:[{surplus:100000},{paid:9998999999}]});
});

test("Desk R17 outstanding QR counts toward the whole-dong limit on independent cash", async ({request}) => {
  const d = await folioStay(request, "QA limit", 1, 2, 0, 900000);
  const c = counter(d);
  const qr = await c.pay(await c.read(), 0, "SEPAY", 900000);
  const v = await c.read();
  expect(v).toMatchObject({waiting:900000, gross:0});
  const cash = await d.api.post(c.url, c.body(v, 1, "CASH", {payerId:v.rooms[1].guests[0].id, amount:9999100000}));
  expect(cash.status()).toBe(400);
  await c.pay(v, 1, "CASH", 450000);
  await settleThroughSignedWebhook(request, await d.api.read<BankPayment>("/api/payments/" + qr.transactionId), 1789, 900000);
  expect(await c.read()).toMatchObject({net:1350000, due:450000});
});

test("Desk R20 a late transfer cannot increase the accepted balance past the upper bound", async ({request}) => {
  test.setTimeout(140_000);
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const r = await c.pay(await c.read(), 0, "SEPAY", 900000);
  const qr = await d.api.read<BankPayment>("/api/payments/" + r.transactionId);
  const paidAt = sePayTransactionDate();
  await expect.poll(async () => (await d.api.read<{status:string}>("/api/payments/" + r.transactionId)).status,
    {timeout:110_000, intervals:[3000]}).toBe("CANCELLED");
  await c.pay(await c.read(), 1, "CASH", 9999100000);
  await settleThroughSignedWebhook(request, qr, 671, 900000, paidAt);
  expect(await c.read()).toMatchObject({blocked:true,rooms:[{paid:0},{paid:9999100000}]});
});

test("Desk R19 fee preview stays current when the other desk shares credit", async ({request,page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 1000000);
  const c = counter(d);
  const own = await c.pay(await c.read(), 0, "CASH", 1200000);
  await c.pay(await c.read(), 1, "CASH", 800000);
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  await page.getByTestId("checkout-modal").getByRole("button", {name:"Thêm phụ phí", exact:true}).click();
  await page.locator('[aria-describedby~="adjustment-help"]').fill("50000");
  const preview = page.getByText("Kết quả dự kiến", {exact:true}).locator("..");
  const v = await c.read();
  const updated = page.waitForResponse(r => r.url().endsWith("/checkout-reconciliation"));
  await c.send(v, 0, "TRANSFER", {paymentId:own.transactionId, amount:200000, payerId:v.rooms[0].guests[0].id,
    confirmed:true, transferConsent:"FINAL_SETTLER"});
  await page.evaluate(() => window.dispatchEvent(new Event("focus")));
  await updated;
  await page.evaluate(() => new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  await expect(preview).toContainText("Thu thêm 50.000");
  await expect(preview.getByText("Thu thêm 50.000 ₫", {exact:true})).toBeVisible();
  expect(await preview.innerText()).not.toMatch(/200.000/);
});

test("Desk R18 do not select a pending cash claim just because it belongs to this booking", async ({request,page}) => {
  const d = await folioStay(request, "QA old", 1, 2, 0, 900000);
  const c = counter(d);
  const own = await c.pay(await c.read(), 0, "CASH", 1000000);
  const v = await c.read();
  await c.send(v, 0, "REFUND", {payerId:v.rooms[0].guests[0].id, paymentId:own.transactionId, amount:100000,
    confirmed:true, channel:"CASH_AT_COUNTER"});
  const qr = await c.pay(await c.read(), 1, "SEPAY", 900000);
  await settleThroughSignedWebhook(request, await d.api.read<BankPayment>("/api/payments/" + qr.transactionId), 1800, 900001);
  const pending = async () => (await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id);
  const outside = (await pending()).find(r => r.amount === 1)!;
  await qaData(await d.api.patch("/api/payments/refunds/" + outside.refundId + "/cancel", {reason:"QA đổi kênh"}));
  const user = await createShiftStaff(request, d.api.token);
  const staff = await desk(request, user.username, user.password);
  const end = await openStaffShift(request, d.api.token, staff.token);
  try {
    await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode, user);
    await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
    const button = page.getByRole("button", {name:/Lập lại khoản hoàn ngoài lệnh/});
    await button.click();
    await page.getByText("Tiền mặt tại quầy", {exact:true}).last().click();
    const confirmChange = page.getByRole("button", {name:"Xác nhận tạo hoàn tiền", exact:true});
    await expect(confirmChange).toBeDisabled();
    await page.getByRole("checkbox", {name:/Khách đồng ý đổi phương thức/}).check();
    await expect(confirmChange).toBeEnabled();
    const restored = page.waitForResponse(r => r.request().method()==="PATCH" && r.url().endsWith("/refund"));
    await confirmChange.click();
    expect((await restored).ok()).toBeTruthy();
    await expect(button).toHaveCount(0);
    expect((await pending()).map(r=>r.amount).sort((a,b)=>a-b)).toEqual([1,100000]);
    expect(await page.locator("#dashboard-confirm-title").count()).toBe(0);
    const sheet = page.getByTestId("checkout-modal");
    await expect(sheet.getByText(/^Nguồn thu ·/)).toHaveCount(2);
    await expect(sheet.getByText(/^Nguồn thu ·/).first()).not.toHaveCSS("word-break", "break-all");
    await expect(sheet).not.toContainText("Staff/Admin");
    await expect(sheet).toContainText("Đã lập lại khoản hoàn vì hồ sơ trước đã bị hủy.");
    const history = sheet.locator("details").filter({hasText:"Lịch sử và nguồn tiền"});
    await history.locator("summary").click();
    await expect(history).toContainText("Tiền mặt");
    await expect(history).toContainText("Chuyển khoản");
    await expect(history).not.toContainText(/· (SUCCESS|CASH|SEPAY|REFUND_PENDING) ·/);
  } finally {
    await end((await desk(request,user.username,user.password)).token);
  }
});

test("Desk R16 a withdrawn legacy proposal stays cancelled when its credit is consumed", async ({request}) => {
  const d = await folioStay(request, "QA old", 1, 2, 1800000, 900000);
  legacyTerms(d.stay.id, 2, 150000, 0, 0, 0);
  const checkout = "/api/reservations/check-out/" + d.stay.id;
  await qaData(await d.api.patch(checkout + "/refund", {refundChannel:"CASH_AT_COUNTER"}));
  const pending = async () => (await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id);
  const claim = (await pending())[0];
  expect(claim.amount).toBeGreaterThan(0);
  await qaData(await d.api.patch(checkout + "/additional-fee", { ...await feeQuote(d.api.read, checkout),additionalFee:claim.amount, reasonCode:"QA_FEE", reason:"QA phí chung"}));
  const path = "/api/payments/refunds/" + claim.refundId;
  await qaData(await d.api.patch(path + "/cancel", {reason:"QA chưa chi", recheckCheckout:true}));
  await qaData(await d.api.patch(checkout, {}));
  expect((await d.api.patch("/api/payments/refund/" + claim.refundId + "/retry", {})).ok()).toBe(false);
  expect(await pending()).toHaveLength(0);
});

test("Desk R15 replacing one dong on a legacy group does not include accepted overpayment", async ({request}) => {
  await reissuedCash(request);
});

async function reissuedCash(request:APIRequestContext) {
  const d = await folioStay(request, "QA old", 1, 2, 0, 900000);
  const fee = async (additionalFee:number) => d.api.patch("/api/reservations/check-out/" + d.stay.id + "/additional-fee",
    { ...await feeQuote(d.api.read, "/api/reservations/check-out/" + d.stay.id),additionalFee, reasonCode:"QA_FEE", reason:"QA phụ phí cũ"});
  await qaData(await fee(100000));
  const read = () => d.api.read<{paymentRevision:string; reservationVersion:number; uncoveredRefundAmount:number}>(d.path + "/checkout-reconciliation");
  const qr = await qaData<BankPayment>(await d.api.post("/api/payments/create", {
    bookingId:d.stay.id, purpose:"FINAL_PAYMENT", expectedAmount:1900000, paymentRevision:(await read()).paymentRevision}));
  await settleThroughSignedWebhook(request, qr, 1567, 1900001);
  const pending = async () => (await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id);
  const claim = (await pending())[0];
  expect(claim.amount).toBe(1);
  await qaData(await d.api.patch("/api/payments/refunds/" + claim.refundId + "/cancel", {reason:"QA đổi phương thức"}));
  await qaData(await fee(0));
  const view = await read();
  expect(view.uncoveredRefundAmount).toBe(1);
  const restore = (consent:boolean) => d.api.patch("/api/reservations/check-out/" + d.stay.id + "/refund",
    {refundChannel:"CASH_AT_COUNTER", expectedRefundAmount:1, paymentRevision:view.paymentRevision,
      reservationVersion:view.reservationVersion, ...(consent ? {channelChangeConfirmed:true} : {})});
  await blocked(await restore(false),/khách đồng ý/);
  expect(await pending()).toHaveLength(0);
  await qaData(await restore(true));
  expect((await pending())[0].refundId).toBe(claim.refundId);
  expect((await pending()).map(r => r.amount)).toEqual([1]);
  return {d,claim};
}

test("Desk R12 identify the verified recipient on the cash handover itself", async ({request, page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const v = await c.read();
  const payerId = v.rooms[0].guests[0].id;
  const recipient = v.rooms[1].guests[0];
  await c.pay(v, -1, "CASH", 900000);
  const own = await c.pay(await c.read(), 0, "CASH", 1000000);
  const credit = {payerId, paymentId:own.transactionId, amount:100000, confirmed:true};
  await c.send(await c.read(), 0, "TRANSFER", {...credit, transferConsent:"FINAL_SETTLER"});
  await c.send(await c.read(), 0, "SEPARATE");
  await c.send(await c.read(), -1, "VERIFY_SETTLER", {recipientId:recipient.id, confirmed:true});
  await c.send(await c.read(), -1, "REFUND", {...credit, recipientId:recipient.id, channel:"CASH_AT_COUNTER"});
  const user = await createShiftStaff(request, d.api.token);
  const staff = await desk(request, user.username, user.password);
  const end = await openStaffShift(request, d.api.token, staff.token);
  await qaData(await fund(d.api,end.shiftId,100000));
  await ntLocal(page);
  try {
    await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode, user);
    await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
    await page.getByTestId("checkout-modal").getByRole("button", {name:"Hoàn tiền mặt",exact:true}).click();
    const dialog = page.locator("#dashboard-confirm-title").locator("../..");
    await expect(dialog).toBeVisible();
    await expect(dialog).toContainText("Được phép giao tiền");
    await expect(dialog).toContainText(recipient.name);
    await expect(dialog).toContainText("#" + recipient.id);
    await expect(dialog).toContainText("Người quyết toán cuối cùng");
    await pictures(page,dialog,"ht01b");
    await dialog.getByRole("button", {name:"Xác nhận đã giao tiền", exact:true}).click();
    await expect.poll(async () => (await c.read()).blocked).toBe(false);
    expect(await c.read()).toMatchObject({net:1800000, due:0, surplus:0});
    expect((await d.options()).occupied).toHaveLength(1);
  } finally {
    await end((await desk(request, user.username, user.password)).token);
  }
});

test("Desk R09 on-time late notice keeps an independent room payment", async ({request}) => {
  test.setTimeout(140_000);
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const r = await c.pay(await c.read(), 0, "SEPAY", 900000);
  const qr = await d.api.read<BankPayment>("/api/payments/" + r.transactionId);
  const paidAt = sePayTransactionDate();
  await expect.poll(async () => (await d.api.read<{status:string}>("/api/payments/" + r.transactionId)).status,
    {timeout:110_000, intervals:[3000]}).toBe("CANCELLED");
  await c.pay(await c.read(), 1, "CASH", 900000);
  await settleThroughSignedWebhook(request, qr, 671, 900000, paidAt);
  expect(await c.read()).toMatchObject({due:0,blocked:false,rooms:[{paid:900000},{paid:900000}]});
});

test("Desk R11 do not carry a tender across a shift change", async ({request, page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const name = (await counter(d).read()).rooms[0].name;
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  const sheet = page.getByTestId("checkout-modal");
  await sheet.getByRole("tab", {name:"Theo căn"}).click();
  await sheet.getByRole("button", {name:"Xem căn " + name}).click();
  await sheet.getByRole("button", {name:"Thu tiền mặt", exact:true}).click();
  const modal = page.getByTestId("whole-stay-tender");
  await modal.getByLabel("Số tiền muốn thu").fill("400000");
  // Simulate only the result of the read after shift handover. No money request.
  await page.route("**/room-departures/settlement*", async route => {
    if (route.request().method() !== "GET") return route.abort();
    const response = await route.fetch();
    const json = await response.json();
    json.data.shiftId++;
    await route.fulfill({response,json});
  });
  const refreshed = page.waitForResponse(r => r.url().includes("room-departures/settlement"));
  await page.evaluate(() => window.dispatchEvent(new Event("focus")));
  await refreshed;
  await page.evaluate(() => new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  await expect(modal.getByRole("button", {name:/Xác nhận đã thu/})).toBeDisabled();
  await page.unrouteAll({behavior:"wait"});
  await expect(modal.getByRole("button", {name:/Xác nhận đã thu/})).toBeDisabled();
});

test("Desk R10 fee preview retains private rights and separates debt", async ({request,page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 1000000);
  const c = counter(d);
  await c.pay(await c.read(), 0, "CASH", 1200000);
  await c.pay(await c.read(), 1, "CASH", 800000);
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  await page.getByTestId("checkout-modal").getByRole("button", {name:"Thêm phụ phí", exact:true}).click();
  await page.locator('[aria-describedby~="adjustment-help"]').fill("50000");
  const preview = page.getByText("Kết quả dự kiến", {exact:true}).locator("..");
  expect(await preview.innerText()).toMatch(/250.000/);
  expect(await preview.innerText()).toMatch(/200.000/);
});

test("Desk R06 fee consumes the earlier shared receipt before another person's surplus", async ({request}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const v = await c.read();
  const payerId = v.rooms[1].guests[0].id;
  const group = await c.send(v, -1, "CASH", {payerId, amount:1300000});
  const own = await c.pay(await c.read(), 0, "CASH", 1000000);
  await c.send(await c.read(), 0, "TRANSFER", {payerId:v.rooms[0].guests[0].id, paymentId:own.transactionId, amount:100000, confirmed:true, transferConsent:"FINAL_SETTLER"});
  await c.send(await c.read(), 0, "SEPARATE");
  const claim = await c.send(await c.read(), -1, "REFUND", {paymentId:group.transactionId, payerId, amount:400000, confirmed:true, channel:"CASH_AT_COUNTER"});
  await qaData(await d.api.patch("/api/reservations/check-out/" + d.stay.id + "/additional-fee", { ...await feeQuote(d.api.read, "/api/reservations/check-out/" + d.stay.id),additionalFee:50000,reasonCode:"QA_EXTRA_FEE",reason:"QA phí chung"}));
  const id = claim.refundIds![0];
  const pending = (await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).find(r => r.refundId === id)!;
  expect(await d.api.read(d.path + "/checkout-reconciliation")).toMatchObject({outdatedCheckoutRefundId:id});
  const start = await d.api.post("/api/reservation-operations/refunds/" + id + "/begin-cash", {version:pending.refundVersion,screen:randomUUID()});
  expect(start.status()).toBe(409);
  await qaData(await d.api.patch("/api/payments/refunds/" + id + "/cancel", {reason:"QA phí thay đổi", recheckCheckout:true}));
  expect(await c.read()).toMatchObject({surplus:450000, refundable:{[group.transactionId!]:350000, [own.transactionId!]:100000}});
});

test("Desk R02 independent room can pay while a short QR is disputed", async ({request}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const qr = await c.pay(await c.read(), 0, "SEPAY", 1000000);
  await settleThroughSignedWebhook(request, await d.api.read<BankPayment>("/api/payments/" + qr.transactionId), 507, 900000);
  const v = await c.read();
  expect(v).toMatchObject({blocked:true, gross:900000, rooms:[{blocked:true},{blocked:false}]});
  expect((await d.api.post(c.url, c.body(v, 0, "GROUP"))).ok()).toBe(false);
  await c.pay(v, 1, "CASH", 450000);
  expect(await c.read()).toMatchObject({blocked:true, gross:1350000, rooms:[{paid:0,blocked:true},{paid:450000,due:450000}]});
  const next = await c.pay(await c.read(), 1, "SEPAY", 450000);
  const detail = await d.api.read<BankPayment>("/api/payments/" + next.transactionId);
  expect(detail.transferContent).toBeTruthy();
  await settleThroughSignedWebhook(request, detail, 508, 450000);
  await payClaim(request, d, 900000);
  expect(await c.read()).toMatchObject({blocked:false, net:900000, due:900000});
});

test("Desk R07 replacing an outside refund preserves the private surplus", async ({request}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  await c.pay(await c.read(), 0, "CASH", 1000000);
  const qr = await c.pay(await c.read(), 1, "SEPAY", 900000);
  await settleThroughSignedWebhook(request, await d.api.read<BankPayment>("/api/payments/" + qr.transactionId), 547, 900001);
  const pending = async () => (await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id);
  const outside = (await pending())[0];
  expect(outside.amount).toBe(1);
  await qaData(await d.api.patch("/api/payments/refunds/" + outside.refundId + "/cancel", {reason:"QA chưa chi"}));
  const view = await d.api.read<{paymentRevision:string; reservationVersion:number; uncoveredRefundAmount:number}>(d.path+"/checkout-reconciliation");
  expect(view.uncoveredRefundAmount).toBe(1);
  const restore = (consent:boolean) => d.api.patch("/api/reservations/check-out/" + d.stay.id + "/refund", {
    refundChannel:"CASH_AT_COUNTER", expectedRefundAmount:1, paymentRevision:view.paymentRevision,
    reservationVersion:view.reservationVersion, channelChangeConfirmed:consent});
  await blocked(await restore(false), /khách đồng ý/);
  expect(await pending()).toHaveLength(0);
  await qaData(await restore(true));
  expect((await pending())[0].refundId).toBe(outside.refundId);
  expect((await pending()).map(r => r.amount)).toEqual([1]);
  await payClaim(request, d, 1);
  expect(await c.read()).toMatchObject({blocked:false, net:1900000, rooms:[{surplus:100000},{}]});
});

test("Desk R05 first refund after a legacy prepayment", async ({request}) => {
  const d = await folioStay(request, "QA An", 2, 2, 400000, 900000);
  legacyTerms(d.stay.id, 2, 150000, 0, 0, 0);
  const c = counter(d);
  const v = await c.read() as FullView;
  expect(v).toMatchObject({surplus:120000, gross:400000});
  await c.send(v, -1, "REFUND", {paymentId:v.sources[0].paymentId, amount:120000, confirmed:true, channel:"CASH_AT_COUNTER"});
  await payClaim(request, d, 120000);
  expect(await c.read()).toMatchObject({net:280000, surplus:0, blocked:false});
});

test("Desk R01 consent applies to the selected receipt only", async ({request, page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const cash = await c.pay(await c.read(), 0, "CASH", 1000000);
  const bank = await c.pay(await c.read(), 0, "SEPAY", 200000);
  await settleThroughSignedWebhook(request, await d.api.read<BankPayment>("/api/payments/" + bank.transactionId), 487, 200000);
  const v = await c.read() as FullView;
  expect(v.rooms[0].surplus).toBe(300000);
  const first = v.sources.find(s => s.paymentId === cash.transactionId)!;
  const move = {confirmed:true, transferConsent:"FINAL_SETTLER", payerId:first.payerId, paymentId:first.paymentId};
  const user = await createShiftStaff(request, d.api.token);
  const staff = await desk(request, user.username, user.password);
  const end = await openStaffShift(request, d.api.token, staff.token);
  try {
    await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode, user);
    await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
    const card = page.getByTestId("checkout-modal").getByText(/CASH/).first().locator("..");
    await expect(card).toContainText("· Tiền mặt");
    await card.getByRole("button", {name:"Chuyển vào tiền chung"}).click();
    await expect(card.getByRole("button", {name:/Khách đồng ý chuyển/})).toContainText("100.000");
  } finally {
    await end((await desk(request, user.username, user.password)).token);
  }
  expect.soft((await d.api.post(c.url, c.body(v, 0, "TRANSFER", {...move, amount:300000}))).ok()).toBe(false);
  const latest = await c.read();
  expect(latest.rooms[0].surplus).toBe(300000);
  await c.send(latest, 0, "TRANSFER", {...move, amount:100000});
  expect(await c.read()).toMatchObject({free:100000, rooms:[{surplus:200000},{}],
    sources:[{transferred:100000},{transferred:0}]});
});

test("Desk R04 grouped departure audit uses real tender amounts", async ({request}) => {
  const d = await folioStay(request, "QA An", 1, 3, 0, 900000);
  const c = counter(d);
  await c.send(await c.read(), 0, "GROUP");
  await c.pay(await c.read(), 1, "CASH", 900000);
  await c.send(await c.read(), 1, "SEPARATE");
  requireIsolation();
  const audit = execFileSync("docker", ["exec", verifiedQaPostgres(), "psql", "-XAtq", "-U", "hotel_qa", "-d", "hotel_qa", "-v", "ON_ERROR_STOP=1", "-c",
    `SELECT detail_json->>'mode', detail_json->>'cashCollected', detail_json->>'qrCollected'
     FROM reservation_audit_logs WHERE reservation_id=${Number(d.stay.id)} AND action='PARTIAL_CHECK_OUT' ORDER BY id`]);
  expect(audit.toString().trim().split(/\r?\n/)).toEqual(["GROUP|0|0","SEPARATE|900000|0"]);
});

test("Desk R03 cancelled checkout proposal cannot be revived after close", async ({request}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 900000);
  const c = counter(d);
  const pay = await c.pay(await c.read(), 0, "CASH", 1000000);
  const v = await c.read();
  const fields = {payerId:v.rooms[0].guests[0].id, paymentId:pay.transactionId, amount:100000, confirmed:true};
  const claim = await c.send(v, 0, "REFUND", {...fields, channel:"CASH_AT_COUNTER"});
  const path = "/api/payments/refund/" + claim.refundIds![0];
  await qaData(await d.api.patch(path + "/cancel", {reason:"QA đổi quyết định trước chi"}));
  await c.send(await c.read(), 0, "TRANSFER", {...fields, transferConsent:"FINAL_SETTLER"});
  await c.pay(await c.read(), 1, "CASH", 800000);
  await c.send(await c.read(), -1, "CLOSE");
  expect((await d.api.patch(path + "/retry", {})).ok()).toBe(false);
  expect((await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).filter(r => r.bookingId === d.stay.id)).toHaveLength(0);
  expect(await d.api.read(d.path + "/invoice")).toMatchObject({netPaidAmount:1800000, balanceAmount:0});
  await d.cleanRooms();
});

test("Desk R32 identify the original payer on a private cash handover", async ({request, page}) => {
  const d = await folioStay(request, "QA Mai", 1, 2, 0, 900000);
  const c = counter(d);
  const v = await c.read();
  const payer = v.rooms[0].guests[0];
  const own = await c.pay(v, 0, "CASH", 1000000);
  await c.send(await c.read(), 0, "REFUND", {payerId:payer.id, paymentId:own.transactionId,
    amount:100000, confirmed:true, channel:"CASH_AT_COUNTER"});
  const user = await createShiftStaff(request, d.api.token);
  const staff = await desk(request, user.username, user.password);
  const end = await openStaffShift(request, d.api.token, staff.token);
  await qaData(await fund(d.api,end.shiftId,100000));
  await ntLocal(page);
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode, user);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  const checkout = page.getByTestId("checkout-modal");
  await checkout.getByRole("button", {name:"Hoàn tiền mặt",exact:true}).click();
  const dialog = page.getByTestId("dashboard-confirm-modal").getByRole("dialog");
  await expect(dialog).toContainText("Được phép giao tiền");
  await expect(dialog).toContainText("Người nộp gốc");
  await expect(dialog).toContainText(payer.name);
  await expect(dialog).toContainText("#" + payer.id);
  await expect(dialog).not.toContainText("Người nhận đã xác minh");
  const confirm = dialog.getByRole("button", {name:"Xác nhận đã giao tiền", exact:true});
  const back = dialog.getByRole("button", {name:"Đóng", exact:true});
  await expect(dialog.getByRole("heading")).toBeFocused();
  await page.keyboard.press("Shift+Tab");
  await expect(confirm).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(back).toBeFocused();
  for (const [width, height] of [[1440,900],[768,900],[390,844],[390,320],[568,320],[320,360]]) {
    await page.setViewportSize({width,height});
    await dialog.evaluate(el => el.scrollTop = 0);
    await expect(dialog.getByRole("heading")).toBeInViewport();
    const layout = await dialog.evaluate(el => ({
      scroll: el.scrollHeight > el.clientHeight,
      overflow: getComputedStyle(el).overflowY,
      extra: el.scrollWidth - el.clientWidth,
    }));
    expect(layout.extra).toBeLessThanOrEqual(1);
    if (layout.scroll) {
      expect(["auto", "scroll"]).toContain(layout.overflow);
      await dialog.hover();
      await page.mouse.wheel(0, 800);
    }
    await expect(back).toBeInViewport({ratio:0.95});
    await expect(confirm).toBeInViewport({ratio:0.95});
    await test.info().attach("R31-" + width + "x" + height, {
      body: await dialog.screenshot({animations:"disabled"}), contentType:"image/png"
    });
  }
  await back.focus();
  await page.keyboard.press("Tab");
  await expect(confirm).toBeFocused();
  await page.keyboard.press("Shift+Tab");
  await expect(back).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
  await expect(checkout).toBeVisible();
  expect(await c.read()).toMatchObject({gross:1000000, net:1000000, blocked:true});
  await page.setViewportSize({width:390,height:844});
  await checkout.getByRole("button", {name:"Tiếp tục xử lý", exact:true}).click();
  await expect(dialog).toContainText(payer.name);
  await dialog.getByRole("button",{name:/Đã kiểm tra chưa giao/}).click();
  await confirm.click();
  await expect.poll(async () => (await c.read()).blocked).toBe(false);
  expect(await c.read()).toMatchObject({net:900000, due:900000, surplus:0});
  expect((await d.options()).occupied).toHaveLength(2);
  await end((await desk(request, user.username, user.password)).token);
});

test("R36 explain disputed transfer and remaining credit",async({request,page})=>{
  const d=await folioStay(request,"QA Source",1,3,0,900000);
  const c=counter(d);
  const v=await c.read();
  const [a,b,other]=v.rooms;
  const source={paymentId:"a",label:"Thu riêng căn "+a.name,reference:"QA-THU",method:"CASH",status:"SUCCESS",
    slotId:a.slotId,payerId:a.guests[0].id,originalRoom:a.name,received:1000000,accepted:1000000,expected:1000000,
    transferred:100000,refunded:0,available:1000000,unmatched:0,temporary:0};
  const model={...v,unresolvedTransfer:true,blocked:true,disputed:true,settlerSources:[],refundable:{},gross:2000000,net:2000000,
    difference:700000,due:700000,applicable:2000000,shared:200000,free:200000,
    rooms:[{...a,paid:900000,due:0,maximum:0},{...b,paid:900000,due:0,maximum:0,blocked:true},{...other,maximum:0}],
    sources:[source,{...source,paymentId:"b",reference:"QA-B",slotId:b.slotId,payerId:b.guests[0].id,
      transferred:0,label:"Thu riêng căn "+b.name,expected:900000,received:900000,accepted:900000,available:900000},
      {...source,paymentId:"group",label:"Thu thêm toàn đơn",slotId:null,reference:"QA-C",transferred:0,
      received:100000,expected:100000,accepted:100000,available:100000}]};
  await page.route("**"+c.url,async r=>{expect(r.request().method()).toBe("GET");await r.fulfill({json:{data:model}})});
  await openDesk(page,"/dashboard/reservations?reservationCode="+d.stay.reservationCode);
  await page.getByRole("button",{name:"Đối soát & trả phòng",exact:true}).click();
  const sheet=page.getByTestId("checkout-modal");
  await expect(sheet.getByText(/Chưa xác định được nguồn tiền chuyển chung/)).toBeVisible();
  await expect(sheet.getByRole("button",{name:"Hoàn tất trả phòng"})).toBeDisabled();
  const hist=sheet.locator('details').filter({hasText:"Lịch sử và nguồn tiền"}).last();
  await hist.locator("summary").first().click();
  await expect(hist).toContainText("Chờ đối soát biên nhận");
  expect.soft(await hist.innerText()).not.toContain("Giữ quyền nhận lại theo người nộp ban đầu");
  await sheet.getByRole("tab",{name:"Theo căn"}).click();
  await sheet.getByRole("button",{name:"Xem căn "+other.name,exact:true}).click();
  await expect(sheet.getByRole("button",{name:"Thu tiền mặt",exact:true})).toBeEnabled();
  expect.soft(await sheet.getByText("Chung còn có thể sử dụng",{exact:true}).count()).toBe(0);
  await expect(sheet.getByLabel("Sử dụng tiền đã thu")).toHaveCount(0);
  expect((await c.read()).gross).toBe(0);
});

test("R37 second partial cash payment has a receipt-specific message",async({request,page})=>{
  const d=await folioStay(request,"QA Amount",1,2,0,900000);
  const c=counter(d);
  const first=await c.read();
  const room=first.rooms[0];
  await c.pay(first,0,"CASH",450000);
  const user=await createShiftStaff(request,d.api.token);
  const staff=await desk(request,user.username,user.password);
  const end=await openStaffShift(request,d.api.token,staff.token);
  await openDesk(page,"/dashboard/reservations?reservationCode="+d.stay.reservationCode,user);
  await page.getByRole("button",{name:"Đối soát & trả phòng",exact:true}).click();
  const sheet=page.getByTestId("checkout-modal");
  await sheet.getByRole("tab",{name:"Theo căn"}).click();
  await sheet.getByRole("button",{name:"Xem căn "+room.name,exact:true}).click();
  await sheet.getByRole("button",{name:"Thu tiền mặt",exact:true}).click();
  const dialog=page.getByTestId("whole-stay-tender");
  await dialog.getByLabel("Số tiền muốn thu").fill("427531");
  await dialog.getByRole("button",{name:/Xác nhận đã thu 427.531/}).click();
  await expect(dialog).toBeHidden();
  const notice=sheet.locator('[role="status"]').filter({hasText:/Khách vẫn đang ở/}).first();
  await expect(notice).toBeVisible();
  expect(await sheet.evaluate(el=>el.contains(document.activeElement))).toBe(true);
  await page.keyboard.press("Enter");
  await expect(sheet.getByText(/Còn thiếu 22.469/).first()).toBeVisible();
  expect(await c.read()).toMatchObject({net:877531,rooms:[{paid:877531,due:22469},{}]});
  expect((await d.options()).occupied).toHaveLength(2);
  await expect(notice).toContainText("Căn "+room.name+" · Đã thu tiền mặt 427.531");
  await end((await desk(request,user.username,user.password)).token);
});

// NT4 tests use an isolated local database and synthetic receipts.
type Desk = Awaited<ReturnType<typeof desk>>;
type Cash = BankClaim & {
  cashReleaseAllowed?:boolean;
  status:string; cashDrawer?:number; cashSource?:string; receiptPayer:string; receiptPayerKey:string;
  verificationRequired:boolean; mayHandOver:boolean; screenOwner:boolean; cashClaimedBy?:string;
  availableCash?:number; cashAfter?:number; verifiedReceiver?:string; transactionId:string; actualRefundAmount?:number;
  payoutStartedAt?:string; validUntil?:string; mine?:boolean; cashBlock?:string; sourceChoice?:boolean;
};
const pending = "/api/payments/refunds/pending";
const shifts = "/api/accounting/cashier-shifts/";
const op = (r:Cash) => "/api/reservation-operations/refunds/"+r.refundId+"/";
const rf = (r:Cash) => "/api/payments/refund/"+r.refundId+"/";
async function getCash(a:Desk,id:number) {
  const rows=(await a.read<Cash[]>(pending)).filter(r=>r.bookingId===id);
  expect(rows).toHaveLength(1);
  return rows[0];
}
function status(a:Desk,r:Cash,screen:string) {
  return a.post(op(r)+"cash-status",{version:r.refundVersion,screen}).then(b=>qaData<Cash>(b));
}
async function start(a:Desk,r:Cash,screen:string,fields:object={}) {
  const current=await status(a,r,screen);
  return a.post(op(r)+"begin-cash",{version:r.refundVersion,screen,expectedDrawer:current.cashDrawer,...fields});
}
function pay(a:Desk,r:Cash,screen:string) {
  return a.patch(rf(r)+"cash-complete",{version:r.refundVersion,screen,confirmed:true});
}
async function ntStaff(ctx:APIRequestContext, a:Desk) {
  const user=await createShiftStaff(ctx,a.token);
  const api=await desk(ctx,user.username,user.password);
  const close=await openStaffShift(ctx,a.token,api.token);
  return {user,api,close,id:close.shiftId};
}
function fund(a:Desk,id:number,amount:number,key=randomUUID()) {
  return a.post(shifts+id+"/cash-in",{amount,reason:"QA safe transfer",externalHandoverConfirmed:true,fundingReference:key});
}
const drawer=(a:Desk,id:number)=>a.read<{expectedCashAmount:number;cashIncomeAmount:number;cashRefundAmount:number;status:string}>(shifts+id);
async function ntCash(ctx:APIRequestContext, amount=100000) {
  const d=await folioStay(ctx,"QA original",1,2,0,900000);
  const c=counter(d);
  const v=await c.read();const payerId=v.rooms[0].guests[0].id;
  const paid=await c.pay(v,0,"CASH",900000+amount);
  await c.send(await c.read(),0,"REFUND",{payerId,paymentId:paid.transactionId,amount,confirmed:true,channel:"CASH_AT_COUNTER"});
  const r=await getCash(d.api,d.stay.id);
  expect(r.amount).toBe(amount);
  console.log("CASE",d.stay.id,amount);
  return {r,d,a:d.api};
}
const accountFor=(name:string)=>({bankCode:"TPB",bankName:"TPBank",accountNumber:"0123456789",accountHolderName:name});
function checkOwner(a:Desk,r:Cash,payer:string,receiver:string,extra:object={}) {
  return a.post(op(r)+"verify-payout",{version:r.refundVersion,paymentId:r.transactionId,amount:r.amount,channel:r.refundChannel,
    payer,receiver,payerKey:r.receiptPayerKey,receiverKey:r.receiptPayerKey,verified:true,basis:"QA-RECEIPT-"+r.bookingId,
    ...extra});
}
async function blocked(response:import("@playwright/test").APIResponse,match:RegExp) {
  const body=await response.text();
  expect([400,403,409],body.substring(0,240)).toContain(response.status());
  expect(body).toMatch(match);
  console.log("DENIED",response.status(),String(match));
}
function snapshot(tag:string,r:Cash){
  console.log(tag,JSON.stringify([r.bookingId,r.amount,r.status,r.refundVersion,r.cashSource,r.cashDrawer,!!r.cashClaimedBy,
      r.mayHandOver,r.availableCash,r.cashAfter,r.screenOwner,r.actualRefundAmount]));
}
test("NT4 Bounded shortage to manager",async({request})=>{
  const {a,r}=await ntCash(request);
  const {api,close,id}=await ntStaff(request,a); const screen=randomUUID();
  await blocked(await start(api,r,screen),/100.000/);
  await qaData(await fund(a,id,99999));
  await blocked(await start(api,r,screen),/thiếu 1/);
  const after=await status(api,r,screen); snapshot("SHORT",after);
  expect(after.availableCash).toBe(99999);
  expect(after.cashClaimedBy).toBeFalsy();expect(after.mayHandOver).toBe(false);
  expect((await drawer(a,id)).cashRefundAmount).toBe(0);
  await close();
  await blocked(await start(api,r,screen),/ca thu ngân|mở ca/i);
  const screen2=randomUUID();
  const claim=await qaData<Cash>(await start(a,r,screen2));snapshot("DIRECT",claim);
  expect(claim).toMatchObject({cashSource:"OFF_SHIFT",mayHandOver:true});
  const paid=await qaData<Cash>(await pay(a,claim,screen2));
  expect(paid).toMatchObject({status:"SUCCEEDED",actualRefundAmount:100000,cashSource:"OFF_SHIFT"});
  expect(await drawer(a,id)).toMatchObject({cashRefundAmount:0,status:"CLOSED",expectedCashAmount:99999});
  snapshot("PAID",paid);
});

type NtStaff = Awaited<ReturnType<typeof ntStaff>>;
const endShift = (s:NtStaff)=>s.api.post("/api/work-schedules/assignments/"+s.close.assignmentId+"/check-out",{note:"QA end"});
async function timed(label:string,fn:()=>Promise<import("@playwright/test").APIResponse>) {
  const t=Date.now();
  console.log("BEGIN",t,label);
  const res=await fn();
  console.log("END",Date.now(),label,res.status());
  return res;
}
const stopped={confirmedUnpaid:true,reason:"QA physical handover stopped and payee confirmed unpaid"};
async function awaitPermit(a:Desk,r:Cash,screen:string) {
  await expect.poll(async()=>(await status(a,r,screen)).mayHandOver,{timeout:6500}).toBe(true);
  return status(a,r,screen);
}
test("NT4 simultaneous drawer and atomic transfer",async({request})=>{
  const first=await ntCash(request);
  const {a,r}=await ntCash(request);
  const s=await ntStaff(request,a),other=await ntStaff(request,a);
  for(const each of [s,other])await qaData(await fund(a,each.id,100000));
  const screens=[randomUUID(),randomUUID()];
  const rows=[first.r,r];
  const attempts=await Promise.all(rows.map((row,i)=>timed("race "+row.bookingId,()=>start(s.api,row,screens[i]))));
  expect(attempts.filter(x=>x.ok())).toHaveLength(1);
  const i=attempts.findIndex(x=>x.ok());
  const held=await qaData<Cash>(attempts[i]);
  snapshot("HELD",held);
  expect(held).toMatchObject({mayHandOver:true,availableCash:100000,cashAfter:0,cashDrawer:s.id});
  await blocked(attempts[1-i],/thiếu 100.000/);
  const spare=await status(s.api,rows[1-i],screens[1-i]);
  expect(spare.availableCash).toBe(0);expect(spare.cashClaimedBy).toBeFalsy();
  const next=randomUUID();
  const tab=await status(s.api,held,next);
  snapshot("TAB",tab);expect(tab.mayHandOver).toBe(false);
  await blocked(await start(s.api,tab,next),/màn hình/);
  await blocked(await pay(s.api,held,next),/màn hình/);
  await blocked(await endShift(s),/hoàn tiền/);
  expect((await drawer(a,s.id)).status).toBe("OPEN");
  const take=(extra:object)=>a.post(op(held)+"release-cash",{version:held.refundVersion,screen:next,...extra});
  await blocked(await take({}),/xác minh/);
  await blocked(await take({...stopped,source:"DRAWER"}),/ca/i);
  const unchanged=await status(s.api,held,screens[i]);
  expect(unchanged).toMatchObject({refundVersion:held.refundVersion,mayHandOver:true,cashDrawer:s.id,cashAfter:0});
  const [ok,no]=await Promise.all([timed("takeover",()=>take(stopped)),timed("other",()=>start(other.api,held,randomUUID()))]);
  expect(ok.ok()).toBe(true);await blocked(no,/thay đổi|phụ trách/);
  // Treat the successful response body as lost. Query the result first.
  const now=await status(a,held,next);snapshot("TAKE",now);
  expect(now).toMatchObject({mine:true,cashSource:"OFF_SHIFT",mayHandOver:false,refundVersion:held.refundVersion+1});
  expect((await status(s.api,held,screens[i])).mayHandOver).toBe(false);
  expect((await status(s.api,spare,screens[1-i])).availableCash).toBe(100000);
  await s.close();
  await blocked(await pay(s.api,held,screens[i]),/thay đổi/);
  const ready=await awaitPermit(a,now,next);
  expect((await status(other.api,held,randomUUID())).mayHandOver).toBe(false);
  const done=await qaData<Cash>(await pay(a,ready,next));snapshot("DONE",done);
  expect(done.status).toBe("SUCCEEDED");
  const held2=await qaData<Cash>(await start(other.api,spare,screens[1-i]));
  expect(held2.mayHandOver).toBe(true);
  const paid2=await qaData<Cash>(await pay(other.api,held2,screens[1-i]));snapshot("EXACT",paid2);
  expect(paid2.actualRefundAmount).toBe(100000);
  await other.close();
  expect((await drawer(a,other.id)).expectedCashAmount).toBe(0);
});


test("NT4 WALK receipt, revoked mandate and next shift",async({request})=>{
  const d=await folioStay(request,"QA AN",2,2,400000,900000);
  legacyTerms(d.stay.id,2,150000,0,0,0);
  const a=d.api,c=counter(d),v=await c.read() as FullView;
  expect(v).toMatchObject({surplus:120000,gross:400000});
  await c.send(v,-1,"REFUND",{paymentId:v.sources[0].paymentId,amount:120000,confirmed:true,channel:"CASH_AT_COUNTER"});
  const r=await getCash(a,d.stay.id);
  snapshot("WALK",r);
  expect(r).toMatchObject({receiptPayer:"QA AN",amount:120000,verificationRequired:true});
  const staff=await ntStaff(request,a);
  await qaData(await fund(a,staff.id,120000));
  const screen=randomUUID();
  for(const api of [staff.api,a]){
    await blocked(await checkOwner(api,r,"QA AN","Khách QA 2"),/không khớp/);
    await blocked(await start(api,r,screen),/xác minh người nhận/);
    expect((await status(api,r,screen)).cashClaimedBy).toBeFalsy();
  }
  expect((await drawer(a,staff.id)).expectedCashAmount).toBe(120000);
  const proxy=await qaData<Cash>(await checkOwner(a,r,"QA AN","Khách QA 2",{receiverKey:"PROXY",mandate:"QA mandate A to B "+r.bookingId}));
  expect(proxy.verifiedReceiver).toBe("Khách QA 2");
  const at=await status(staff.api,proxy,screen);
  expect(at.cashDrawer).toBe(staff.id);
  const claim={version:proxy.refundVersion,screen};
  for (const expectedDrawer of [undefined,0,staff.id+1]) {
    await blocked(await staff.api.post(op(r)+"begin-cash",{...claim,expectedDrawer}),/Ca thu ngân đã thay đổi/);
  }
  expect((await staff.api.post(op(r)+"begin-cash",{version:claim.version,expectedDrawer:at.cashDrawer})).status()).toBe(400);
  const untouched=await status(staff.api,proxy,screen);
  expect(untouched.cashClaimedBy).toBeFalsy();
  expect(untouched.refundVersion).toBe(proxy.refundVersion);
  expect((await drawer(a,staff.id)).cashRefundAmount).toBe(0);
  const held=await qaData<Cash>(await start(staff.api,proxy,screen));snapshot("PROXY",held);
  expect(held.mayHandOver).toBe(true);
  const revoked=await qaData<Cash>(await checkOwner(a,held,"QA AN","Khách QA 2",{revoke:true,reason:"QA payer withdrew mandate"}));
  const dead=await status(staff.api,revoked,screen); snapshot("REVOKED",dead);
  expect(dead).toMatchObject({mine:true,mayHandOver:false,verificationRequired:true,availableCash:120000,cashAfter:0});
  await blocked(await pay(staff.api,held,screen),/thay đổi/);
  await blocked(await endShift(staff),/hoàn tiền/);
  await blocked(await checkOwner(a,revoked,"QA AN","QA AN"),/chưa nhận/);
  const back=await qaData<Cash>(await checkOwner(a,revoked,"QA AN","QA AN",{verifiedUnpaid:true,reason:stopped.reason}));
  const next=randomUUID();
  const paused=await qaData<Cash>(await start(staff.api,back,next,stopped));
  snapshot("ROTATE",paused);
  expect(paused).toMatchObject({cashDrawer:staff.id,screenOwner:true,mayHandOver:false});
  expect((await status(staff.api,paused,screen)).screenOwner).toBe(false);
  const ready=await awaitPermit(staff.api,paused,next);
  expect(ready).toMatchObject({verifiedReceiver:"QA AN",cashAfter:0,availableCash:120000});
  snapshot("READY",ready);
  await blocked(await pay(staff.api,ready,screen),/màn hình|quyền|đối soát/i);
  expect((await drawer(a,staff.id)).cashRefundAmount).toBe(0);
  const done=await qaData<Cash>(await pay(staff.api,ready,next));snapshot("A",done);
  expect(done).toMatchObject({actualRefundAmount:120000,verifiedReceiver:"QA AN"});
  expect(await drawer(a,staff.id)).toMatchObject({cashRefundAmount:120000,expectedCashAmount:0});
  console.log("WALK NET",r.bookingId,400000,120000,280000,staff.id);
  await staff.close();
  expect(await c.read()).toMatchObject({net:280000,surplus:0,blocked:false});
  const second=await ntStaff(request,a);
  const old=await status(second.api,r,randomUUID());
  expect(old.status).toBe("SUCCEEDED");expect(old.mayHandOver).toBe(false);
  await qaData(await second.api.patch("/api/reservations/check-out/"+r.bookingId,{}));
  expect(await a.read<Invoice>(d.path+"/invoice")).toMatchObject({totalAmount:280000,netPaidAmount:280000,balanceAmount:0});
  await second.close();
  await d.cleanRooms();
});


type Manual=Cash & {recipientId:string;recipientVersion:number;accountHolderName:string;accountNumber:string;
  proofAssetId?:number; transferContent:string;refundQrCodeUrl?:string;awaitingStaffConfirmation:boolean};
const bankStart=(a:Desk,r:Cash,screen=randomUUID())=>a.post(op(r)+"begin",{version:r.refundVersion,screen});
const details=(a:Desk,r:Cash)=>a.read<Manual>(rf(r)+"manual-details");
async function setAccount(a:Desk,r:Cash,name:string,number="0123456789"){
  await qaData(await a.put("/api/payments/refunds/"+r.refundId+"/recipient",{...accountFor(name),accountNumber:number}));
  return (await a.read<Cash[]>(pending)).find(row=>row.refundId===r.refundId)!;
}
async function confirmedDebit(a:Desk,r:Cash,receiver:string){
  const row=await details(a,r);
  expect(row).toMatchObject({verifiedReceiver:receiver,status:"SUCCEEDED",amount:1,completionMethod:"SEPAY_WEBHOOK"});
  expect(row.refundQrCodeUrl).toBeFalsy();
  expect((await a.read<Cash[]>(pending)).find(p=>p.refundId===r.refundId)).toBeFalsy();
  console.log("QR receipt",r.bookingId,row.refundVersion,receiver,row.status);
}
async function transferOne(request:APIRequestContext,a:Desk,r:Cash,receiver:string){
  const screen=randomUUID();
  const row=await qaData<Manual>(await bankStart(a,r,screen));
  expect((await details(a,r)).refundQrCodeUrl).toBeFalsy();
  await blocked(await bankStart(a,row),/nơi khác/);
  expect(row.refundQrCodeUrl).toBeTruthy();expect(row.transferContent).toContain("TK");
  expect(row.accountHolderName).toBe(receiver);
  expect(row.accountNumber==="0123456789").toBe(true);
  expect(row.verifiedReceiver).toBe(receiver);
  console.log("QR verified",r.bookingId,row.refundVersion,receiver,1);
  const out={id:Date.now()+864,gateway:"TPBank",transactionDate:sePayTransactionDate(),
    accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,content:row.transferContent,transferType:"out",
    transferAmount:1,accumulated:0,referenceCode:"NT4"+Date.now()};
  await deliverSignedWebhook(request,out);
  await confirmedDebit(a,r,receiver);
}
test("NT4 QR exact B instead of A and C",async({request})=>{
  const d=await folioStay(request,"QA A",1,2,0,1000000);
  const a=d.api;
  const x=await a.read<{paymentRevision:string}>(d.path+"/checkout-reconciliation");
  const qr=await qaData<BankPayment>(await a.post("/api/payments/create",{bookingId:d.stay.id,purpose:"FINAL_PAYMENT",expectedAmount:2000000,paymentRevision:x.paymentRevision}));
  await settleThroughSignedWebhook(request,qr,7901,2000001);
  let r=await getCash(a,d.stay.id);snapshot("EXCESS",r);
  expect(r).toMatchObject({amount:1,transactionId:qr.transactionId,verificationRequired:true});
  for(const wrong of ["QA A","QA C"]){
    r=await setAccount(a,r,wrong);
    expect((await details(a,r)).refundQrCodeUrl).toBeFalsy();
    await blocked(await checkOwner(a,r,"QA B",wrong,{account:accountFor(wrong)}),/không khớp/);
    await blocked(await bankStart(a,r),/xác minh người nhận/);
    expect((await getCash(a,r.bookingId)).payoutStartedAt).toBeFalsy();
  }
  r=await setAccount(a,r,"QA B");
  await blocked(await checkOwner(a,r,"QA B","QA B",{account:{...accountFor("QA B"),accountNumber:"123456789"}}),/không khớp/);
  const verified=await qaData<Cash>(await checkOwner(a,r,"QA B","QA B",{account:accountFor("QA B")}));
  expect(verified.verifiedReceiver).toBe("QA B");
  const changed=await setAccount(a,verified,"QA A");
  await blocked(await bankStart(a,verified),/xác minh|thay đổi/);
  expect(changed.verificationRequired).toBe(true);
  r=await setAccount(a,changed,"QA B");
  const valid=await qaData<Cash>(await checkOwner(a,r,"QA B","QA B",{account:accountFor("QA B")}));
  await transferOne(request,a,valid,"QA B");
  expect(await d.closeAndClean()).toMatchObject({totalAmount:2000000,netPaidAmount:2000000});
});


test("NT4 manager selects outside or own open drawer",async({request})=>{
  const first=await ntCash(request),{a,r}=await ntCash(request);
  const s=await ntStaff(request,a);
  const viewed=await status(s.api,first.r,randomUUID());
  expect(viewed.cashClaimedBy).toBeFalsy();
  const {id}=await qaData<{id:number}>(await a.post(shifts.slice(0,-1),{note:"QA actual own shift"}));
  await qaData(await fund(a,id,500000));
  for (const [index,row] of [first.r,r].entries()){
    const target=index?"DRAWER":"OFF_SHIFT";
    const screen=randomUUID();
    const choice=await status(a,row,screen);
    expect(choice.sourceChoice).toBe(true);
    if(!index)await blocked(await start(a,row,screen),/nguồn/);
    const received=await qaData<Cash>(await start(a,row,screen,{source:target,expectedDrawer:index?id:null}));
    snapshot(target,received);
    expect(received.mayHandOver).toBe(true);
    const reload=await status(a,received,screen);
    expect(reload.cashSource).toBe(target);
    expect(reload.cashDrawer??null).toBe(index?id:null);
    if(!index)await s.close();
    const done=await qaData<Cash>(await pay(a,received,screen));
    expect(done.cashSource).toBe(target);
    expect((await drawer(a,id))).toMatchObject({cashRefundAmount:index?100000:0,expectedCashAmount:index?400000:500000});
  }
  await qaData(await a.post(shifts+id+"/close",{note:"QA manager end"}));
  expect((await drawer(a,id)).status).toBe("CLOSED");
});

test("NT4 linked shift intersects funding and payment",async({request})=>{
  // Extra clean rooms are created by the isolated fixture, never a change to an existing stay.
  for(const [withFund,withClose] of [[true,false],[false,true],[true,true]]){
    const {a,r}=await ntCash(request);
    const s=await ntStaff(request,a);
    const ref=randomUUID();
    await qaData(await fund(a,s.id,500000,ref));
    expect((await status(s.api,r,randomUUID())).cashClaimedBy).toBeFalsy();
    if(!withFund) {
      await qaData(await fund(a,s.id,500000,ref));
      expect((await drawer(a,s.id)).expectedCashAmount).toBe(500000);
    }
    const screen=randomUUID();
    const held=await qaData<Cash>(await start(s.api,r,screen));snapshot("RACE",held);
    expect(held).toMatchObject({cashAfter:400000,mayHandOver:true});
    const [paid,income,close]=await Promise.all([
      timed("paid",()=>pay(s.api,held,screen)),
      withFund ? timed("fund",()=>fund(a,s.id,30000)) : null,
      withClose ? timed("close",()=>endShift(s)) : null,
    ]);
    const result=await qaData<Cash>(paid);
    expect(result.actualRefundAmount).toBe(100000);
    if(close && !close.ok())await blocked(close,/hoàn tiền/);
    if(income && !income.ok()){
      expect(close?.ok()).toBe(true);await blocked(income,/ca/i);
    }
    const after=await drawer(a,s.id);
    expect(after).toMatchObject({cashRefundAmount:100000,expectedCashAmount:400000+(income?.ok()?30000:0),status:close?.ok()?"CLOSED":"OPEN"});
    if(!close?.ok())await s.close();
    const reread=await status(s.api,r,screen);
    expect(reread.status).toBe("SUCCEEDED");expect(reread.mayHandOver).toBe(false);
  }
  const a=await desk(request),s=await ntStaff(request,a);
  const [income,close]=await Promise.all([timed("fund only",()=>fund(a,s.id,60000)),timed("close only",()=>endShift(s))]);
  await qaData(close);
  if(!income.ok())await blocked(income,/ca/i);
  expect(await drawer(a,s.id)).toMatchObject({expectedCashAmount:income.ok()?60000:0,status:"CLOSED"});
});

type QaPage=import("@playwright/test").Page;
type QaModal=import("@playwright/test").Locator;
const card=(page:QaPage,r:Cash)=>page.locator('[data-refund-id="'+r.refundId+'"]').first();
async function pictures(page:QaPage,box:QaModal,tag:string){
  await expect(box).toBeVisible();
  for(const [width,height] of [[1440,900],[768,850],[390,730],[768,450]]){
    await page.setViewportSize({width,height});
    await box.evaluate(b=>new Promise<void>(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>{b.scrollTop=0;resolve()}))));
    const layout=await box.evaluate(b=>({
      width:b.clientWidth,overflow:b.scrollWidth-b.clientWidth,
      left:b.getBoundingClientRect().left, right:b.getBoundingClientRect().right-innerWidth,
      height:b.clientHeight, focus:b.contains(document.activeElement)
    }));
    console.log(tag,width,height,JSON.stringify(layout));
    expect.soft(layout.overflow).toBeLessThanOrEqual(1);
    expect.soft(layout.left).toBeGreaterThanOrEqual(-1);expect.soft(layout.right).toBeLessThanOrEqual(1);
    await box.screenshot({path:process.env.NT_DIR+"/"+tag+"-"+width+"-"+height+".png",animations:"disabled",
      mask:[box.locator('img, input[name="payer"], input[name="basis"]'),box.getByText(/0123456789/)]});
  }
  await page.setViewportSize({width:1440,height:900});
}
async function ntLocal(page:QaPage) {
  await page.context().route("**/*",route=>{
    const u=new URL(route.request().url());
    if(["localhost","127.0.0.1"].includes(u.hostname)||["data:","blob:"].includes(u.protocol))return route.continue();
    return route.abort();
  });
}


test("NT4 lost after delivery and interrupted shift",async({request})=>{
  const {r,a}=await ntCash(request);
  const s=await ntStaff(request,a);
  await qaData(await fund(a,s.id,100000));
  const page=randomUUID();
  await blocked(await s.api.post(op(r)+"begin-cash",{version:r.refundVersion,screen:page,expectedDrawer:s.id-1}),/Ca thu ngân đã thay đổi/);
  const held=await qaData<Cash>(await start(s.api,r,page));
  expect(held.mayHandOver).toBe(true);
  const when=new Date().toISOString();
  const review=(api:Desk,row:Cash,action:string,fields:object={})=>api.post(op(row)+"review-cash",
    {action,version:row.refundVersion,verified:true,evidence:"QA receipt held with recipient "+r.bookingId,...fields});
  const report=await qaData<Cash>(await review(s.api,held,"REPORT"));
  const frozen=await status(s.api,report,page);snapshot("UNKNOWN",frozen);
  expect(frozen).toMatchObject({reportedCash:true,mayHandOver:false,mine:true,cashDrawer:s.id});
  await blocked(await start(s.api,report,page,stopped),/Không giao/);
  await blocked(await a.post(op(r)+"release-cash",{version:report.refundVersion,screen:randomUUID(),...stopped}),/Không giao/);
  await blocked(await endShift(s),/hoàn tiền/);
  await blocked(await review(s.api,report,"RECORD",{deliveredAt:"2020-01-01T00:00:00Z"}),/thời điểm/);
  expect((await drawer(a,s.id)).cashRefundAmount).toBe(0);
  const actual=await qaData<Cash>(await review(s.api,report,"RECORD",{deliveredAt:when}));snapshot("PRIOR",actual);
  expect(actual).toMatchObject({actualRefundAmount:100000,status:"SUCCEEDED"});
  expect((await drawer(a,s.id)).cashRefundAmount).toBe(100000);
  await s.close();
});

test("NT4 counter 600 and 300 with stale tab and network",async({request,page})=>{
  const h=await ntCash(request,400000);
  const {a,r}=await ntCash(request,300000);
  const s=await ntStaff(request,a);
  const screen=randomUUID();
  await qaData(await fund(a,s.id,1000000));
  const held=await qaData<Cash>(await start(s.api,h.r,screen));snapshot("OTHER",held);
  expect(held).toMatchObject({availableCash:1000000,cashAfter:600000});
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",s.user);
  const box=page.getByTestId("dashboard-confirm-modal");
  const action=card(page,r).getByRole("button",{name:"Hoàn tiền mặt",exact:true});
  let claims=0,posts=0;
  page.on("request",req=>{
    if(req.url().endsWith("/begin-cash"))claims++;
    if(req.url().endsWith("/cash-complete"))posts++;
  });
  await action.dblclick();
  await expect(box).toContainText("Được phép giao tiền");
  expect(claims).toBe(1);
  await expect(box).toContainText(/Quỹ khả dụng[^0-9]*600.000/);
  await expect(box).toContainText(/Khả dụng sau hoàn[^0-9]*300.000/);
  await pictures(page,box,"drawer");
  const second=await page.context().newPage();
  await second.goto("/dashboard/reservations");
  await card(second,r).getByRole("button",{name:"Tiếp tục xử lý"}).click();
  const tab=second.getByTestId("dashboard-confirm-modal");
  await expect(tab).toContainText("màn hình");
  await expect(tab).not.toContainText("Được phép giao tiền");
  await expect(tab.getByRole("button",{name:"Xác nhận đã giao tiền"})).toHaveCount(0);
  await pictures(second,tab,"second");
  await second.goto("/dashboard/work-schedules");
  await second.getByRole("button",{name:"Check-out cuối ca",exact:true}).click();
  const end=second.getByRole("dialog").last();
  await end.locator("textarea").fill("QA known handover outstanding");
  await end.getByRole("button",{name:"Xác nhận check-out"}).click();
  await expect(end.getByText("Xem khoản hoàn")).toHaveCount(2);
  await expect(end).toContainText(/300.000/);await expect(end).toContainText(/400.000/);
  await pictures(second,end,"end");
  await end.locator('a[href$="'+r.refundId+'"]').click();
  await expect(card(second,r)).toBeVisible();
  await page.bringToFront();
  await page.context().setOffline(true);
  await expect(box).not.toContainText("Được phép giao tiền");
  await page.context().setOffline(false);
  await box.getByRole("button",{name:"Kiểm tra trạng thái"}).click();
  await expect(box.getByRole("button",{name:/Đã kiểm tra chưa giao/})).toBeVisible();
  await expect(box).not.toContainText("Được phép giao tiền");
  await box.getByRole("button",{name:/Đã kiểm tra chưa giao/}).click();
  await expect(box).toContainText("Được phép giao tiền");
  // A second tab may rotate the session. Let the real client handle the 401,
  // then lose only the response to the one accepted handover.
  const commands=new Set<string>();
  const responses:number[]=[];
  await page.route("**/cash-complete",async route=>{
    const req=route.request();
    const headers=req.headers();
    const key=headers["idempotency-key"];
    const operator=headers["x-desk-operator"];
    if(!key || !operator || !req.postData()) return route.abort();
    commands.add(JSON.stringify([req.url(),key,operator,req.postData()]));
    const response=await route.fetch();
    responses.push(response.status());
    if(!response.ok()) return route.fulfill({response});
    await route.abort();
  });
  const confirm=box.getByRole("button",{name:"Xác nhận đã giao tiền"});
  await confirm.focus();await page.keyboard.press("Enter");
  await expect(box).toContainText("Đã hoàn tất. Không giao lại.");
  console.log("Cash completion responses",responses);
  expect([[200],[401,200]]).toContainEqual(responses);
  expect(posts).toBe(responses.length);
  expect(commands.size).toBe(1);
  const reread=await desk(request,s.user.username,s.user.password);
  const after=await status(reread,r,randomUUID());snapshot("LOST",after);
  expect(after.status).toBe("SUCCEEDED");
  expect((await drawer(a,s.id)).expectedCashAmount).toBe(700000);
  const rest=await status(reread,held,screen);
  expect(rest).toMatchObject({availableCash:700000,cashAfter:300000,mine:true});
  const takeover=randomUUID();
  const rotated=await qaData<Cash>(await start(reread,rest,takeover,stopped));
  const valid=await awaitPermit(reread,rotated,takeover);
  expect((await status(reread,held,screen)).mayHandOver).toBe(false);
  await qaData(await pay(reread,valid,takeover));
  await s.close(reread.token);
  expect((await drawer(a,s.id)).expectedCashAmount).toBe(300000);
});

async function walkProposal(request:APIRequestContext,name:string){
  const d=await folioStay(request,name,2,2,400000,900000);
  legacyTerms(d.stay.id,2,150000,0,0,0);
  const c=counter(d);
  const v=await c.read() as FullView;
  expect(v).toMatchObject({surplus:120000,gross:400000});
  await c.send(v,-1,"REFUND",{paymentId:v.sources[0].paymentId,amount:120000,confirmed:true,channel:"CASH_AT_COUNTER"});
  const r=await getCash(d.api,d.stay.id);
  expect(r).toMatchObject({amount:120000,receiptPayer:name,verificationRequired:true});
  snapshot("WALK",r);
  return {r,a:d.api,d};
}
test("NT4 verify on current cash form",async({request,page})=>{
  const {r}=await walkProposal(request,"QA ORIGINAL A");
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",{username:"admin",password:"123456"});
  await card(page,r).getByRole("button",{name:"Xác minh người nhận"}).click();
  const box=page.getByTestId("dashboard-confirm-modal");
  await expect(box).toContainText("QA ORIGINAL A");
  await expect(box.locator("input[name=payer]")).toHaveCount(0);
  await pictures(page,box,"check-a");
  await box.locator('input[name=basis]').fill("QA613-walk original receipt A");
  await box.locator('input[name=verified]').check();
  await box.getByRole("button",{name:"Xác minh người nhận"}).click();
  await expect(box).toContainText("QA ORIGINAL A");
  const go=box.getByRole("button",{name:"Hoàn tiền mặt",exact:true});
  await expect(go).toBeEnabled();
  await go.focus();await page.keyboard.press("Enter");
  await expect(box).toContainText("Được phép giao tiền");
  await expect(box).toContainText("Quản lý chi ngoài ca");
  await pictures(page,box,"outside");
  const finish=box.getByRole("button",{name:"Xác nhận đã giao tiền"});
  await finish.click();
  await expect(box).not.toBeVisible();
  const b=await desk(request);const done=await status(b,r,randomUUID());snapshot("DIRECT",done);
  expect(done).toMatchObject({actualRefundAmount:120000,cashSource:"OFF_SHIFT",verifiedReceiver:"QA ORIGINAL A",status:"SUCCEEDED"});
});

test("NT4 reprice only when manager verifies not delivered",async({request})=>{
  const {a,r,d}=await walkProposal(request,"QA PRICE");
  const s=await ntStaff(request,a);
  await qaData(await fund(a,s.id,120000));
  const page=randomUUID();
  const valid=await qaData<Cash>(await checkOwner(s.api,r,"QA PRICE","QA PRICE"));
  const held=await qaData<Cash>(await start(s.api,valid,page));
  expect(held.mayHandOver).toBe(true);
  const checkout="/api/reservations/check-out/"+r.bookingId;
  const fee=await a.patch(checkout+"/additional-fee",{ ...await feeQuote(a.read, checkout),additionalFee:120000,reasonCode:"QA_FEE",reason:"QA changed before delivery"});
  await qaData(fee);
  const now=await status(s.api,held,page); snapshot("OUTDATED",now);
  expect(now.mayHandOver).toBe(false);
  const manager=await status(a,held,randomUUID());
  expect(manager).toMatchObject({mayRecalculate:true});
  const review=(api:Desk,verified:boolean)=>api.post(op(r)+"review-cash",{version:held.refundVersion,
    action:"REPRICE",evidence:"QA manager confirmed stopped and guest unpaid",verified});
  await blocked(await review(s.api,true),/quản lý|quyền|forbidden|admin/i);
  await blocked(await review(a,false),/đối chiếu/);
  const cancel=await qaData<Cash>(await review(a,true));
  expect(cancel.status).toBe("CANCELLED");
  expect((await drawer(a,s.id)).expectedCashAmount).toBe(120000);
  await s.close();
  await qaData(await a.patch(checkout,{}));
  expect(await a.read<Invoice>(d.path+"/invoice")).toMatchObject({totalAmount:400000,netPaidAmount:400000,balanceAmount:0});
});

test("NT4 authorized whole stay advance keeps applied money",async({request,page})=>{
  const d=await folioStay(request,"QA A",1,2,0,450000);
  const c=counter(d),a=d.api;
  const receipt=await c.pay(await c.read(),-1,"SEPAY",1000000);
  const qr=await a.read<BankPayment>("/api/payments/"+receipt.transactionId);
  await settleThroughSignedWebhook(request,qr,9637,1000001);
  const before=await c.read() as FullView;
  expect(before).toMatchObject({blocked:true,gross:1000001,sources:[{accepted:1000000,unmatched:1}]});
  const r=await getCash(a,d.stay.id);snapshot("QR-ADVANCE",r);
  expect(r).toMatchObject({verificationRequired:true,amount:1});
  const ready=await setAccount(a,r,"QA B");
  const approved=await qaData<Cash>(await checkOwner(a,ready,"QA B","QA B",{account:accountFor("QA B")}));
  const empty=await ntStaff(request,a);
  expect((await drawer(a,empty.id)).expectedCashAmount).toBe(0);
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",empty.user);
  await card(page,r).getByRole("button",{name:/Mở QR/}).click();
  const box=page.getByTestId("manual-refund-modal");
  await expect(box).toContainText("Người nhận đã xác minh · QA B");
  await pictures(page,box,"payer-b");
  const staff=await desk(request,empty.user.username,empty.user.password);
  await transferOne(request,staff,approved,"QA B");
  const after=await c.read();
  expect(after).toMatchObject({blocked:false,net:1000000,surplus:100000});
  expect((await drawer(a,empty.id)).expectedCashAmount).toBe(0);
  await empty.close(staff.token);
  console.log("ADVANCE",r.bookingId,1000001,1,1000000,100000);
});

test("NT4 two staffed desks and a change of source before cash",async({request})=>{
  const {r,a}=await ntCash(request);
  const first=await ntStaff(request,a),second=await ntStaff(request,a);
  const desks=[first,second],pages=[randomUUID(),randomUUID()];
  for(const user of desks)await qaData(await fund(a,user.id,100000));
  const firstViews=await Promise.all(desks.map((s,i)=>status(s.api,r,pages[i])));
  for(const row of firstViews){
    expect(row.mayHandOver).toBe(false);expect(row.availableCash).toBe(100000);
    expect(row.cashClaimedBy).toBeFalsy();
  }
  const tries=await Promise.all(desks.map((s,i)=>timed("desk"+i,()=>s.api.post(op(r)+"begin-cash",{
    version:r.refundVersion,screen:pages[i],expectedDrawer:s.id,
  }))));
  const winner=tries.findIndex(x=>x.ok());
  expect(tries.filter(x=>x.ok())).toHaveLength(1);
  await blocked(tries[1-winner],/thay đổi|phụ trách/);
  const before=await Promise.all(desks.map((s,i)=>status(s.api,r,pages[i])));
  before.forEach((row,i)=>snapshot("DESK"+i,row));
  expect(before.map(x=>x.mayHandOver)).toEqual([winner===0,winner===1]);
  expect(before[0].cashDrawer).toBe(before[1].cashDrawer);
  const {id}=await qaData<{id:number}>(await a.post(shifts.slice(0,-1),{note:"QA own drawer"}));
  await qaData(await fund(a,id,100000));
  const screen=randomUUID(),current=before[winner];
  const taken=await qaData<Cash>(await a.post(op(r)+"release-cash",{
    version:current.refundVersion,screen,source:"OFF_SHIFT",...stopped}));
  expect(taken.cashSource).toBe("OFF_SHIFT");snapshot("OUTSIDE",taken);
  for(const s of desks){
    expect(await drawer(a,s.id)).toMatchObject({expectedCashAmount:100000,cashRefundAmount:0});
    await s.close();
  }
  await blocked(await start(a,taken,screen,{source:"DRAWER",expectedDrawer:id}),/chưa chi/);
  const changed=await qaData<Cash>(await start(a,taken,screen,{source:"DRAWER",expectedDrawer:id,...stopped}));
  expect(changed).toMatchObject({cashDrawer:id,cashSource:"DRAWER",mayHandOver:false});
  await blocked(await pay(a,taken,screen),/thay đổi/);
  const ready=await awaitPermit(a,changed,screen);
  const done=await qaData<Cash>(await pay(a,ready,screen));snapshot("OWN",done);
  expect(done).toMatchObject({cashDrawer:id,cashSource:"DRAWER",actualRefundAmount:100000});
  expect(await drawer(a,id)).toMatchObject({cashRefundAmount:100000,expectedCashAmount:0});
  await qaData(await a.post(shifts+id+"/close",{note:"QA own drawer closed"}));
});

test("NT4 dropped claims, replaced session and uncertain manager response",async({request,page,browser,baseURL})=>{
  const {a,r}=await ntCash(request);
  const s=await ntStaff(request,a);
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",s.user);
  const box=page.getByTestId("dashboard-confirm-modal");
  const open=card(page,r).getByRole("button",{name:"Hoàn tiền mặt",exact:true});
  const inspect=box.getByRole("button",{name:"Kiểm tra trạng thái"});
  await open.click();
  await expect(box).toContainText(/thiếu 100.000/);
  await expect(box.getByRole("button",{name:/Xác nhận đã giao/})).toHaveCount(0);
  await pictures(page,box,"short");
  await box.getByRole("button",{name:"Đóng",exact:true}).click();
  await qaData(await fund(a,s.id,100000));
  let received=0;
  await page.route("**/begin-cash",route=>route.abort(),{times:1});
  await open.click();
  await expect(box.getByRole("alert")).toBeVisible();
  await expect(box).not.toContainText("Được phép giao tiền");
  const before=await status(a,r,randomUUID());snapshot("DROP_BEFORE",before);
  expect(before.cashClaimedBy).toBeFalsy();
  expect(before.refundVersion).toBe(r.refundVersion);
  expect(await drawer(a,s.id)).toMatchObject({cashRefundAmount:0,expectedCashAmount:100000});
  await inspect.click();
  await expect(box.getByRole("alert")).toHaveCount(0);
  await page.route("**/begin-cash",async route=>{
    const resp=await route.fetch();
    expect(resp.ok()).toBe(true);received++;
    await route.abort();
  },{times:1});
  await box.getByRole("button",{name:"Hoàn tiền mặt",exact:true}).click();
  await expect(box.getByRole("alert")).toBeVisible();
  await expect(box).not.toContainText("Được phép giao tiền");
  const held=await status(a,r,randomUUID());snapshot("DROP_AFTER",held);
  expect(held.cashClaimedBy).toBeTruthy();
  expect(held.cashDrawer).toBe(s.id);
  expect(await drawer(a,s.id)).toMatchObject({cashRefundAmount:0,expectedCashAmount:100000});
  expect(received).toBe(1);
  await inspect.click();
  await box.getByRole("button",{name:/Đã kiểm tra chưa giao/}).click();
  await expect(box).toContainText("Được phép giao tiền");
  const denied=page.waitForResponse(res=>res.url().endsWith("/cash-status")&&[401,403].includes(res.status()),{timeout:9000});
  const fresh=await desk(request,s.user.username,s.user.password);
  console.log("OLD_SESSION",(await denied).status());
  await expect(page.getByText(/Được phép giao tiền/)).toHaveCount(0);
  const elsewhere=await status(fresh,r,randomUUID());
  expect(elsewhere).toMatchObject({mayHandOver:false,cashDrawer:s.id,mine:true});
  const {id}=await qaData<{id:number}>(await a.post(shifts.slice(0,-1),{note:"QA manager drawer"}));
  const other=await browser.newPage({baseURL});
  await ntLocal(other);
  await openDesk(other,"/dashboard/reservations",{username:"admin",password:"123456"});
  await card(other,r).getByRole("button",{name:"Xem khoản hoàn"}).click();
  const m=other.getByTestId("dashboard-confirm-modal");
  const take=m.getByRole("button",{name:"Tiếp nhận và hoàn tiền"});
  await expect(take).toBeDisabled();
  await m.getByLabel("Chọn nguồn chi").selectOption("OFF_SHIFT");
  await m.getByLabel("Căn cứ đã dừng").fill("QA both counters stopped, no handover, cash verified");
  await m.getByLabel(/Đã dừng ở nơi cũ/).check();
  await expect(take).toBeEnabled();
  await pictures(other,m,"source");
  await other.route("**/release-cash",async route=>{
    const resp=await route.fetch();
    expect(resp.ok()).toBe(true);received++;
    await route.abort();
  },{times:1});
  await take.click();
  await expect.poll(()=>received).toBe(2);
  await expect(m).not.toContainText("Được phép giao tiền");
  const transferred=await status(fresh,r,randomUUID());snapshot("DROP_TRANSFER",transferred);
  expect(transferred).toMatchObject({cashSource:"OFF_SHIFT",mayHandOver:false,mine:false});
  expect(await drawer(fresh,s.id)).toMatchObject({cashRefundAmount:0,expectedCashAmount:100000});
  await s.close(fresh.token);
  await m.getByRole("button",{name:"Kiểm tra trạng thái"}).click();
  await m.getByRole("button",{name:/Đã kiểm tra chưa giao/}).click();
  await expect(m).toContainText("Được phép giao tiền");
  await expect(m).toContainText("Không ảnh hưởng quỹ lễ tân");
  await m.getByRole("button",{name:"Xác nhận đã giao tiền"}).click();
  await expect(m).not.toBeVisible();
  await other.close();
  const last=await desk(request);
  const done=await status(last,r,randomUUID());snapshot("RECOVERED",done);
  expect(done).toMatchObject({status:"SUCCEEDED",cashSource:"OFF_SHIFT",actualRefundAmount:100000});
  expect(await drawer(last,id)).toMatchObject({cashRefundAmount:0,expectedCashAmount:0});
  await qaData(await last.post(shifts+id+"/close",{note:"QA closed"}));
});

test("NT4 expired bank proxy is locked and reportable until verified unpaid",async({request,page})=>{
  const d=await folioStay(request,"QA A",1,2,0,1000000);
  const a=d.api;
  const x=await a.read<{paymentRevision:string}>(d.path+"/checkout-reconciliation");
  const qr=await qaData<BankPayment>(await a.post("/api/payments/create",{bookingId:d.stay.id,purpose:"FINAL_PAYMENT",
    expectedAmount:2000000,paymentRevision:x.paymentRevision}));
  await settleThroughSignedWebhook(request,qr,9676,2000001);
  const r=await setAccount(a,await getCash(a,d.stay.id),"QA A");
  const mandate={receiverKey:"PROXY",mandate:"QA B to A before desk opens",account:accountFor("QA A")};
  const until=Date.now()+13000;
  const checked=await qaData<Cash>(await checkOwner(a,r,"QA B","QA A",{...mandate,expires:new Date(until).toISOString()}));
  snapshot("EXPIRING",checked);
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",{username:"admin",password:"123456"});
  await card(page,r).getByRole("button",{name:/Mở QR/}).click();
  const box=page.getByTestId("manual-refund-modal");
  await expect(box).toContainText(mandate.mandate);
  let navigations=0, begins=0;
  page.on("framenavigated",frame=>{if(frame===page.mainFrame())navigations++;});
  page.on("request",req=>{if(req.url().endsWith("/begin"))begins++;});
  const opened=page.waitForResponse(resp=>resp.url().endsWith("/begin"));
  await box.getByRole("button",{name:"Bắt đầu chuyển khoản bằng QR"}).click();
  const issued=await (await opened).json();
  expect(issued.verifiedReceiver).toBe("QA A");
  expect(issued.refundQrCodeUrl).toBeTruthy();
  expect(issued.refundId).toBe(r.refundId);
  const expired=page.waitForResponse(resp=>resp.url().endsWith("/manual-details")&&Date.now()>until+100,{timeout:24000});
  const locked=await (await expired).json();
  expect(locked).toMatchObject({payoutReconciliationRequired:true,mayReportUnknown:true});
  expect(locked.refundQrCodeUrl).toBeFalsy();
  await expect(box.getByAltText("QR chuyển khoản hoàn tiền")).toHaveCount(0);
  await expect(box.getByRole("button",{name:"Bắt đầu chuyển khoản bằng QR"})).toHaveCount(0);
  const uncertain=box.getByRole("button",{name:"Đã gửi lệnh hoặc chưa chắc"});
  await expect(uncertain).toBeVisible();
  await pictures(page,box,"expired");
  expect(locked.refundId).toBe(issued.refundId);
  expect(navigations).toBe(0);
  expect(begins).toBe(1);
  console.log("ORIGINAL",r.bookingId,issued.refundVersion,locked.refundVersion,Date.now()-until,
    "ms after expiry, navigations",navigations,"begins",begins,"can report",locked.mayReportUnknown);
  const report=page.waitForResponse(resp=>resp.url().endsWith("/return-to-qr"));
  await uncertain.click();
  expect((await report).ok()).toBe(true);
  await expect(uncertain).toHaveCount(0);
  const b=await desk(request);
  const frozen=await getCash(b,d.stay.id);
  const record=await details(b,frozen);
  expect(record).toMatchObject({payoutReconciliationRequired:true,mayReportUnknown:false,status:"REQUESTED"});
  expect(record.refundQrCodeUrl).toBeFalsy();
  expect(frozen.refundVersion).toBeGreaterThan(issued.refundVersion);
  snapshot("FROZEN",frozen);
  await blocked(await b.patch(rf(r)+"manual-fallback/open",{reason:"QA no authorization",refundVersion:frozen.refundVersion}),/xác minh/);
  const recovery="/api/reservation-operations/"+d.stay.id+"/refunds/"+r.refundId+"/";
  // Synthetic bank issued no outbound event or payment attempt. The viewer has stopped.
  await page.close();
  expect((await b.post(recovery+"verify-unpaid",{reason:"QA bank and ledger no debit, operator stopped"})).ok()).toBe(true);
  expect((await b.post(recovery+"resume",{reason:"QA single unresolved amount remains 1"})).ok()).toBe(true);
  const same=await getCash(b,d.stay.id);
  expect(same).toMatchObject({refundId:r.refundId,verificationRequired:true,amount:1});
  expect(same.payoutStartedAt).toBeFalsy();
  const valid=await qaData<Cash>(await checkOwner(b,same,"QA B","QA A",{...mandate,mandate:"QA B to A renewed after reconciliation"}));
  await transferOne(request,b,valid,"QA A");
});

function cashTrace(r:Cash) {
  const output=execFileSync("docker",["exec","-i",verifiedQaPostgres(),"psql","-XAtq","-U","hotel_qa","-d","hotel_qa",
    "-v","ON_ERROR_STOP=1","-v","refund="+r.refundId],{encoding:"utf8",input:`
    BEGIN READ ONLY;
    SELECT json_build_object('booking',r.reservation_id,'v',r.version,'holder',r.cash_claim_user_id,
      'drawer',r.cash_claim_shift_id,'source',r.cash_source,'receipt',left(md5(r.payment_transaction_id),12),
      'paid',coalesce(r.actual_refund_amount,0),'status',r.status,'screen',left(r.cash_screen_hash,10),
      'held',case when r.status='REQUESTED' and r.cash_claim_shift_id is not null then r.amount else 0 end,
      'journal',(select count(*) from financial_journal_entries where refund_id=r.id),
      'drawerOut',(select count(*) from cash_movements where refund_id=r.id),
      'transfers',(select count(*) from reservation_audit_logs where target_id=r.id and details like 'Bàn giao trực tiếp%'),
      'flagged',(select count(*) from reservation_audit_logs where target_id=r.id and action='PROVIDER_EVENT_REVIEW_REQUIRED'),
      'debits',(select count(*) from payment_provider_events e where e.payment_code=r.refund_code
          and lower(e.transfer_type)='out' and e.amount=r.amount and e.status='REVIEW_REQUIRED'))
    FROM payment_refunds r WHERE r.id=:'refund';
    COMMIT;`});
  const trace=JSON.parse(output);
  console.log("TRACE",JSON.stringify(trace));
  return trace;
}

for (const delivered of [false,true]) test("NT4 late debit following R15, delivered="+delivered,async({request})=>{
  const {d,claim}=await reissuedCash(request);
  const a=d.api;
  const refund=await getCash(a,d.stay.id);
  expect(refund).toMatchObject({refundId:claim.refundId,refundCode:claim.refundCode,refundChannel:"CASH_AT_COUNTER"});
  const checked=await qaData<Cash>(await checkOwner(a,refund,"QA B","QA B"));
  const staff=await ntStaff(request,a);
  await qaData(await fund(a,staff.id,1));
  const page=randomUUID(),manager=randomUUID();
  const held=await qaData<Cash>(await start(staff.api,checked,page));
  expect(held).toMatchObject({mayHandOver:true,verifiedReceiver:"QA B",cashDrawer:staff.id});
  if(delivered) {
    expect(await qaData(await pay(staff.api,held,page))).toMatchObject({status:"SUCCEEDED",actualRefundAmount:1});
    await staff.close();
  }
  const before=cashTrace(held);
  expect(before).toMatchObject({paid:Number(delivered),journal:Number(delivered),debits:0,flagged:0});
  const out={id:Date.now()+411,gateway:"TPBank",transactionDate:sePayTransactionDate(),
    accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,content:"QA "+claim.refundCode,transferType:"out",
    transferAmount:1,accumulated:0,referenceCode:"NT4LATE"+Date.now()};
  // The fixture delivers the signed payload, checks the acknowledgement, then delivers its duplicate.
  await deliverSignedWebhook(request,out);
  const current=await status(staff.api,held,page);
  const other=await status(a,held,manager);
  snapshot("AFTER_DEBIT",current);
  expect(other.cashReleaseAllowed).toBe(false);
  expect(current.mayHandOver).toBe(false);
  if(!delivered) {
    await blocked(await pay(staff.api,held,page),/đối soát/);
    await blocked(await a.post(op(held)+"release-cash",{version:held.refundVersion,screen:manager,...stopped}),/kết quả/);
    expect(current).toMatchObject({cashDrawer:staff.id,mine:true,availableCash:1,cashAfter:0});
  }
  expect(await drawer(a,staff.id)).toMatchObject({cashRefundAmount:Number(delivered),expectedCashAmount:delivered?0:1});
  expect(cashTrace(held)).toEqual({...before,debits:1,flagged:1});
});

async function cancelledReceipt(request:APIRequestContext,bank=false) {
  const a=await desk(request),customer=await desk(request,"customer1");
  const date=(n:number)=>new Intl.DateTimeFormat("sv-SE",{timeZone:"Asia/Ho_Chi_Minh"}).format(Date.now()+n*86400000);
  const stay={checkIn:date(9)+"T14:00:00",checkOut:date(12)+"T10:00:00",guestCount:1};
  const rooms=[{roomTypeId:1,quantity:1,lineGuestCount:1}];
  const {quoteId,quoteHash}=await qaData<{quoteId:string;quoteHash:string}>(
    await customer.post("/api/pricing/quote",{...stay,rooms}));
  const booking=await qaData<{id:number;totalAmount:number}>(await customer.post("/api/reservations",{
    ...stay,roomTypes:rooms,quoteId,quoteHash,paymentPlan:"PREPAY_100"}));
  expect(booking.totalAmount).toBeGreaterThanOrEqual(500000);
  const paid=await qaData<BankPayment>(await customer.post("/api/payments/create",{
    bookingId:booking.id,provider:"SEPAY",purpose:"DEPOSIT"}));
  expect(paid.expectedAmount).toBe(booking.totalAmount);
  console.log("CANCELLATION",booking.id,paid.expectedAmount,paid.expectedAmount-500000);
  await settleThroughSignedWebhook(request,paid,9304);
  await qaData(await a.patch("/api/reservations/confirm/"+booking.id,{}));
  await qaData(await a.patch("/api/reservations/cancel/"+booking.id+"/staff",{
    cancellationReason:"QA hủy trước nhận phòng",refundPayment:true,refundChannel:bank?"MANUAL_BANK_TRANSFER":"CASH_AT_COUNTER",
    cancellationPenaltyAmount:paid.expectedAmount-500000,penaltyReasonCode:"LATE_CANCELLATION",
    penaltyNote:"Điều khoản hủy theo chứng từ QA"}));
  const r=await getCash(a,booking.id);
  expect(r).toMatchObject({amount:500000,transactionId:paid.transactionId,
    status:bank?"AWAITING_CUSTOMER_INFO":"REQUESTED",cancellationRefund:true});
  return {a,r,customer};
}

// Fail only the selected QA transfer AFTER the row update. Never change a payment or a posted ledger entry.
async function failTakeover(r:Cash,admin:Desk) {
  const sql=(input:string)=>execFileSync("docker",["exec","-i",verifiedQaPostgres(),"psql","-XAtq","-U","hotel_qa",
    "-d","hotel_qa","-v","ON_ERROR_STOP=1","-v","target="+r.refundId],{input,encoding:"utf8"});
  const before=cashTrace(r);
  sql(`BEGIN;
    CREATE FUNCTION qa_stop_cash_transfer() RETURNS trigger LANGUAGE plpgsql AS $$
    BEGIN RAISE EXCEPTION 'QA rollback before cash transfer commit' USING ERRCODE='23514'; END; $$;
    CREATE TRIGGER qa_stop_cash_transfer AFTER UPDATE ON payment_refunds FOR EACH ROW
      WHEN (OLD.id=:'target' AND NEW.cash_source='OFF_SHIFT') EXECUTE FUNCTION qa_stop_cash_transfer();
    COMMIT;`);
  try {
    const failed=await admin.post(op(r)+"release-cash",{version:r.refundVersion,screen:randomUUID(),...stopped});
    console.log("INJECTED_FAILURE",failed.status());
    expect(failed.ok()).toBe(false);
  } finally {
    sql("BEGIN; DROP TRIGGER qa_stop_cash_transfer ON payment_refunds; DROP FUNCTION qa_stop_cash_transfer(); COMMIT;");
  }
  expect(cashTrace(r)).toEqual(before);
}

test("NT4 cancellation direct manager transfer survives interrupted handover",async({request,page:counterPage,browser,baseURL})=>{
  const {a,r:unverified}=await cancelledReceipt(request);
  const r=await verifyCancellation(a,unverified);
  const b=await ntStaff(request,a),staff=await ntStaff(request,a);
  for(const person of [staff,b]) await qaData(await fund(a,person.id,500000));
  const url="/dashboard/reservations";
  await ntLocal(counterPage);
  await openDesk(counterPage,url,staff.user);
  const initialBox=counterPage.getByTestId("dashboard-confirm-modal");
  await card(counterPage,r).getByRole("button",{name:"Hoàn tiền mặt",exact:true}).click();
  const begin=initialBox.getByRole("button",{name:"Bắt đầu giao tiền",exact:true});
  await expect(begin).toBeEnabled();
  await expect(initialBox).toContainText("500.000");
  await expect(initialBox).toContainText(paidBy);
  await expect(initialBox).toContainText("Đã đối chiếu biên nhận gốc");
  expect(cashTrace(r)).toMatchObject({holder:null,held:0,paid:0});
  await begin.focus();
  await pictures(counterPage,initialBox,"cancel-start");
  const initial=counterPage.waitForResponse(x=>x.url().endsWith("/begin-cash"));
  await begin.press("Enter");
  const started=await initial;
  expect(started.status()).toBe(200);
  const original=started.request().postDataJSON();
  expect(original.expectedDrawer).toBe(staff.id);
  await expect(initialBox).toContainText("Được phép giao tiền");
  // Finish observing A on this screen before a fresh login replaces its session.
  await initialBox.getByRole("button",{name:"Đóng",exact:true}).click();
  await expect(initialBox).not.toBeVisible();
  await counterPage.close();
  const sender=await desk(request,staff.user.username,staff.user.password);
  const held=await status(sender,r,original.screen);
  expect(held).toMatchObject({mayHandOver:true,cashDrawer:staff.id,mine:true});
  const before=cashTrace(r);
  expect(before).toMatchObject({held:500000,paid:0,journal:0,drawer:staff.id});
  const generic="/api/reservation-operations/"+r.bookingId+"/refunds/"+r.refundId+"/";
  await blocked(await a.post(generic+"verify-unpaid",{reason:stopped.reason}),/phiếu giao tiền/);
  await blocked(await a.post(generic+"resume",{reason:stopped.reason}),/xác minh/);
  expect(cashTrace(r)).toEqual(before);
  const review=(person:Desk,row:Cash,action:string,evidence:string)=>person.post(op(r)+"review-cash",
    {version:row.refundVersion,action,verified:true,evidence});
  const unknown=await qaData<Cash>(await review(sender,held,"REPORT","QA interruption, delivery not established"));
  await blocked(await a.post(op(r)+"release-cash",{version:unknown.refundVersion,screen:randomUUID(),...stopped}),/kết quả/);
  await blocked(await pay(sender,unknown,original.screen),/đối soát/);
  expect(cashTrace(r)).toMatchObject({holder:before.holder,drawer:staff.id,held:500000,paid:0});
  const unpaid=await qaData<Cash>(await review(a,unknown,"UNPAID",stopped.reason));
  await failTakeover(unpaid,a);
  const old=await status(sender,unpaid,original.screen);
  expect(old).toMatchObject({mine:true,screenOwner:false,mayHandOver:false,availableCash:500000,cashAfter:0});
  const page=await browser.newPage({baseURL});
  const box=page.getByTestId("dashboard-confirm-modal");
  await ntLocal(page);
  await openDesk(page,url,{username:"admin",password:"123456"});
  // Navigation refreshes the QA session. Use the current document's operator for the read-back.
  const inspected=page.waitForRequest(req=>req.url().endsWith(op(r)+"cash-status"));
  await card(page,r).getByRole("button",{name:"Xem khoản hoàn"}).click();
  const session=await (await inspected).headerValue("authorization");
  expect(Boolean(session?.startsWith("Bearer "))).toBe(true);
  const admin=connectedDesk(request,session!.slice(7));
  const take=box.getByRole("button",{name:"Tiếp nhận và hoàn tiền"});
  const attest=async()=>{
    await box.getByLabel("Căn cứ đã dừng").fill(stopped.reason);
    await box.getByLabel(/Đã dừng ở nơi cũ/).check();
    await expect(take).toBeEnabled();
  };
  await expect(take).toBeDisabled();
  await attest();
  const unchanged=cashTrace(r);
  let dropped=0;
  await page.route("**/release-cash",route=>{dropped++;return route.abort("connectionreset");},{times:1});
  await take.click();
  await expect.poll(()=>dropped).toBe(1);
  await expect(box).not.toContainText("Được phép giao tiền");
  expect(cashTrace(r)).toEqual(unchanged);
  const previous=await status(sender,r,original.screen);
  const pendingManager=await status(admin,r,randomUUID());
  snapshot("NOT_SENT_A",previous);snapshot("NOT_SENT_ADMIN",pendingManager);
  expect(previous).toMatchObject({mine:true,cashDrawer:staff.id,availableCash:500000,cashAfter:0});
  expect(pendingManager).toMatchObject({mine:false,mayHandOver:false,cashReleaseAllowed:true});
  expect(await drawer(admin,staff.id)).toMatchObject({status:"OPEN",expectedCashAmount:500000,cashRefundAmount:0});
  await box.getByRole("button",{name:"Đóng",exact:true}).click();
  await card(page,r).getByRole("button",{name:"Xem khoản hoàn"}).click();
  await expect(take).toBeDisabled();
  await attest();
  const screenB=randomUUID();
  const results=await Promise.all([page.waitForResponse(x=>x.url().endsWith("/release-cash")),take.click(),
    b.api.post(op(r)+"begin-cash",{version:previous.refundVersion,screen:screenB,expectedDrawer:b.id})]);
  const transfer=results[0];
  expect(transfer.status()).toBe(200);
  await blocked(results[2],/phụ trách|thay đổi/i);
  const target=transfer.request().postDataJSON().screen;
  expect(target).not.toBe(original.screen);
  const prior=await status(sender,r,original.screen);
  expect(prior).toMatchObject({mine:false,mayHandOver:false,screenOwner:false});
  await blocked(await pay(sender,prior,original.screen),/phụ trách/);
  const denied=await status(b.api,r,screenB);
  expect(denied).toMatchObject({mine:false,mayHandOver:false});
  const moved=cashTrace(r);
  expect(moved).toMatchObject({source:"OFF_SHIFT",drawer:null,held:0,paid:0,journal:0,drawerOut:0,transfers:1,receipt:before.receipt});
  expect(moved.holder).not.toBe(before.holder);
  await staff.close(sender.token);
  await b.close();
  const ready=await awaitPermit(admin,prior,target);
  snapshot("AFTER_A",prior);snapshot("AFTER_B",denied);snapshot("AFTER_ADMIN",ready);
  await expect(box).toContainText("Được phép giao tiền");
  await expect(box).toContainText("Quản lý chi ngoài ca");
  const finish=box.getByRole("button",{name:"Xác nhận đã giao tiền"});
  await finish.focus();
  await pictures(page,box,"cancel-manager");
  // Polling must refresh the current receipt without appending another recipient.
  await expect(box.getByTestId("cancellation-recipient")).toHaveCount(1);
  await page.waitForResponse(x=>x.url().endsWith("/cash-status") && x.ok());
  await expect(box.getByTestId("cancellation-recipient")).toHaveCount(1);
  const posting=page.waitForResponse(x=>x.url().endsWith("/cash-complete"));
  await finish.press("Enter");
  const result=await posting;
  expect(result.status()).toBe(200);
  expect(result.request().headers()["idempotency-key"]).toBeTruthy();
  await expect(box).not.toBeVisible();
  const done=await status(admin,r,target);
  expect(done).toMatchObject({refundId:r.refundId,transactionId:r.transactionId,status:"SUCCEEDED",actualRefundAmount:500000});
  expect(cashTrace(r)).toMatchObject({holder:moved.holder,paid:500000,journal:1,drawerOut:0,transfers:1,held:0});
  for(const person of [staff,b]) expect(await drawer(admin,person.id)).toMatchObject({
    status:"CLOSED",expectedCashAmount:500000,cashRefundAmount:0});
  expect(await admin.read("/api/reservations/"+r.bookingId)).toMatchObject({status:"CANCELLED"});
  await page.close();
});

// 4B.2.4A. Synthetic register entries belong to the current cancellation only.
const paidBy = "Nguyễn Thị Bình";
const delegateName = "Trần Văn Cường";
const register = "Sổ ủy quyền 21/12 mục 3";

async function verifyCancellation(a:Desk,r:Cash) {
  const view=await status(a,r,randomUUID());
  expect(view.verificationRequired).toBe(true);
  const checked=await qaData<Cash>(await checkOwner(a,view,paidBy,paidBy,{basis:"ORIGINAL_RECEIPT"}));
  expect(checked).toMatchObject({verificationRequired:false,verifiedReceiver:paidBy,amount:500000});
  expect(cashTrace(checked)).toMatchObject({held:0,paid:0,holder:null,journal:0});
  return checked;
}

async function depositLayouts(page:QaPage,box:QaModal,tag:string,action:QaModal) {
  for (const [width,height] of [[1440,900],[768,850],[390,730]]) {
    await page.setViewportSize({width,height});
    await action.focus();
    await action.scrollIntoViewIfNeeded();
    const visible=await action.evaluate(b=>{
      const rect=b.getBoundingClientRect();
      const el=document.elementFromPoint(rect.left+rect.width/2,rect.top+rect.height/2);
      return b.contains(el) && document.activeElement===b && rect.top>=0 && rect.bottom<=innerHeight;
    });
    const panel=box.getByRole("dialog");
    const innerOverflow=await panel.evaluate(b=>b.scrollWidth-b.clientWidth);
    expect.soft(innerOverflow).toBeLessThanOrEqual(1);
    const overflow=await box.evaluate(b=>b.scrollWidth-b.clientWidth);
    console.log("LAYOUT",tag,width,height,JSON.stringify({visible,overflow,innerOverflow}));
    expect.soft(visible).toBe(true);
    expect.soft(overflow).toBeLessThanOrEqual(1);
    if (process.env.NT_DIR) {
      const form=box.getByTestId("cancellation-recipient");
      await form.scrollIntoViewIfNeeded();
      await form.screenshot({path:process.env.NT_DIR+"/"+tag+"-"+width+".png",animations:"disabled"});
      await action.scrollIntoViewIfNeeded();
      await panel.screenshot({path:process.env.NT_DIR+"/"+tag+"-box-"+width+".png",animations:"disabled",
        mask:[box.locator("img,canvas"),box.getByText(/0123456789/)]});
    }
  }
  await page.setViewportSize({width:1440,height:900});
}

test("4B.2.4A cash guard and unsubmitted fields stay on one receipt",async({request,page})=>{
  const {a,r}=await cancelledReceipt(request);
  const current=await status(a,r,randomUUID());
  const screen=randomUUID();
  await blocked(await start(a,current,screen,{source:"OFF_SHIFT"}),/xác minh người nhận/);
  for(const who of ["An",paidBy]) await blocked(await checkOwner(a,current,who,who,{basis:who}),
    who==="An" ? /Đối chiếu người nộp và chứng từ trước khi xác minh/ : /chứng từ cọc/);
  await blocked(await checkOwner(a,current,paidBy,delegateName,
    {basis:"BANK_RECORD",receiverKey:"PROXY",mandate:"Chị Bình đã đồng ý"}),/thỏa thuận|xác nhận/);
  expect(await a.read("/api/reservations/"+r.bookingId)).toMatchObject({status:"CANCELLED"});
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",{username:"admin",password:"123456"});
  const nav=card(page,r).getByRole("button",{name:"Xác minh người nhận",exact:true});
  let writes=0;
  page.on("request",q=>{if(q.url().includes(r.refundId)&&/\/(verify-payout|begin-cash|cash-complete)$/.test(q.url()))writes++;});
  await nav.click();
  const box=page.getByTestId("dashboard-confirm-modal");
  const form=box.getByTestId("cancellation-recipient");
  const begin=box.getByRole("button",{name:"Bắt đầu giao tiền",exact:true});
  const payer=form.getByLabel("Người nộp tiền");
  await expect(form).toContainText("Chờ xác minh người nhận");
  await expect(form.locator("input,select")).toHaveCount(2);
  await expect(payer).toHaveValue("");
  await payer.fill("Nguyễn Thị Bình ".repeat(6).trim());
  await expect(begin).toBeDisabled();
  await expect(form.getByRole("radio")).toHaveCount(0);
  await form.getByLabel("Căn cứ xác minh").selectOption("BANK_RECORD");
  await expect(form.getByRole("radio",{name:"Chính người nộp"})).toBeChecked();
  await form.getByRole("radio",{name:"Người nhận thay"}).check();
  await expect(form.getByRole("textbox")).toHaveCount(2);
  await form.getByLabel("Họ tên người nhận thay").fill("Người nhận thử");
  await form.getByLabel("Căn cứ nhận thay").fill("Tôi đồng ý");
  await expect(begin).toBeDisabled();
  await depositLayouts(page,box,"missing",box.getByRole("button",{name:"Đóng",exact:true}));
  await form.getByRole("radio",{name:"Chính người nộp"}).check();
  await form.getByRole("radio",{name:"Người nhận thay"}).check();
  await expect(form.getByLabel("Họ tên người nhận thay")).toHaveValue("");
  await box.getByRole("button",{name:"Đóng",exact:true}).click();
  await page.reload();
  await nav.click();
  await expect(payer).toHaveValue("");
  await expect(begin).toBeDisabled();
  expect(writes).toBe(0);
  expect(cashTrace(r)).toMatchObject({v:current.refundVersion,holder:null,held:0,paid:0,journal:0});
  console.log("WAIT_PAYEE",r.bookingId,500000,writes);
});

test("4B.2.4A delegate cash confirmed once then reloaded from history",async({request,page})=>{
  const {a,r}=await cancelledReceipt(request);
  const checked=await verifyCancellation(a,r);
  const record=await a.read<{reservationCode:string}>("/api/reservations/"+r.bookingId);
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",{username:"admin",password:"123456"});
  await card(page,r).getByRole("button",{name:"Hoàn tiền mặt",exact:true}).click();
  const box=page.getByTestId("dashboard-confirm-modal");
  const form=box.getByTestId("cancellation-recipient");
  await expect(form.getByRole("radio",{name:"Chính người nộp"})).toBeChecked();
  await expect(form.getByRole("textbox")).toHaveCount(0);
  await expect(box).toContainText("Quản lý chi ngoài ca");
  await form.getByRole("radio",{name:"Người nhận thay"}).check();
  await expect(form.getByRole("textbox")).toHaveCount(2);
  const begin=box.getByRole("button",{name:"Bắt đầu giao tiền",exact:true});
  await expect(begin).toBeDisabled();
  await form.getByLabel("Họ tên người nhận thay").fill(delegateName);
  await form.getByLabel("Căn cứ nhận thay").fill(register);
  await expect(begin).toBeEnabled();
  await depositLayouts(page,box,"proxy",begin);
  let begins=0,finishes=0;
  page.on("request",q=>{
    if(q.url().endsWith("/begin-cash"))begins++;
    if(q.url().endsWith("/cash-complete"))finishes++;
  });
  const started=page.waitForResponse(x=>x.url().endsWith("/begin-cash"));
  await begin.dblclick();
  await expect(box).toBeVisible();
  const event=await started;
  expect(event.status()).toBe(200);
  const held=await event.json();
  expect(held.cancellationReceipt).toMatchObject({receiver:delegateName,payer:paidBy,holder:paidBy,proxy:true,version:checked.refundVersion});
  expect(held.cancellationReceipt.deliveredTo).toBeFalsy();
  expect(cashTrace(r)).toMatchObject({held:0,source:"OFF_SHIFT",paid:0,journal:0});
  // If the short screen authorization elapsed during the drawer check, the
  // operator must first establish that this exact receipt is still unpaid.
  const permit=box.getByRole("status").filter({hasText:"Được phép giao tiền"});
  const resume=box.getByRole("button",{name:/Đã kiểm tra chưa giao/});
  await expect(permit.or(resume)).toBeVisible();
  if(await resume.isVisible()){
    await expect(permit).toHaveCount(0);
    expect([begins,finishes]).toEqual([1,0]);
    expect(cashTrace(r)).toMatchObject({held:0,source:"OFF_SHIFT",paid:0,journal:0});
    await resume.click();
  }
  await expect(permit).toBeVisible();
  const finish=box.getByRole("button",{name:"Xác nhận đã giao tiền",exact:true});
  const confirmed=page.waitForResponse(x=>x.url().endsWith("/cash-complete"));
  await finish.focus();
  await finish.press("Enter");
  expect((await confirmed).status()).toBe(200);
  expect(cashTrace(r)).toMatchObject({paid:500000,journal:1,drawerOut:0});
  expect([begins,finishes]).toEqual([1,1]);
  await expect(box).toBeHidden();
  await page.goto("/dashboard/reservations?reservationCode="+record.reservationCode);
  const link=page.getByRole("article").filter({hasText:record.reservationCode}).getByRole("button",{name:/Hồ sơ hoàn tiền.*500/});
  const openedHistory=page.waitForResponse(x=>x.url().endsWith("/cash-status"));
  await link.click();
  const response=await openedHistory;
  expect(response.status()).toBe(200);
  expect(response.request().postDataJSON().version).toEqual(expect.any(Number));
  expect((await response.json()).refundId).toBe(r.refundId);
  await expect(form).toContainText("Người thực nhận · "+delegateName);
  await expect(form).toContainText("Người có quyền nhận · "+paidBy);
  await expect(form).toContainText("Người giao tiền");
  await expect(begin).toHaveCount(0);
  await depositLayouts(page,box,"history",box.getByRole("button",{name:"Đóng",exact:true}));
  console.log("CASH_PROXY",r.bookingId,begins,finishes);
});

test("4B.2.4A QR with missing sender details, receipt and delayed duplicate debit",async({request,page})=>{
  // Keep ntLocal's external-network block. Serve a local image only for the issued QR URL.
  let requestedImage = "";
  await page.route(/^https:\/\/vietqr\.app\/img\?/, async route => {
    if (route.request().resourceType() !== "image") return route.abort();
    requestedImage = route.request().url();
    await route.fulfill({contentType:"image/svg+xml", body:'<svg xmlns="http://www.w3.org/2000/svg" width="128" height="128"><text x="10" y="60">QA TEST</text></svg>'});
  });
  const {a,r,customer}=await cancelledReceipt(request,true);
  expect(r.status).toBe("AWAITING_CUSTOMER_INFO");
  await qaData(await customer.put("/api/payments/refunds/"+r.refundId+"/recipient",accountFor(paidBy)));
  const selected=await details(a,r);
  await blocked(await bankStart(a,selected),/xác minh người nhận/);
  expect(selected.refundQrCodeUrl).toBeFalsy();
  expect(selected.transferContent).toBeFalsy();
  expect(cashTrace(r)).toMatchObject({held:0,paid:0,journal:0});
  await ntLocal(page);
  await openDesk(page,"/dashboard/reservations",{username:"admin",password:"123456"});
  await card(page,r).getByRole("button",{name:/Mở QR/}).click();
  const box=page.getByTestId("manual-refund-modal");
  const form=box.getByTestId("cancellation-recipient");
  const begin=box.getByRole("button",{name:"Bắt đầu chuyển khoản bằng QR",exact:true});
  await expect(form).toContainText("Chờ xác minh người nhận");
  await expect(begin).toBeDisabled();
  await expect(box.getByAltText("QR chuyển khoản hoàn tiền")).toHaveCount(0);
  await form.getByLabel("Người nộp tiền").fill("An");
  await form.getByLabel("Căn cứ xác minh").selectOption("BANK_RECORD");
  await expect(form).toContainText("Khác chủ tài khoản");
  await expect(begin).toBeDisabled();
  await form.getByLabel("Người nộp tiền").fill(paidBy);
  await expect(begin).toBeEnabled();
  await depositLayouts(page,box,"qr",begin);
  const opened=page.waitForResponse(x=>x.url().endsWith("/begin"));
  await begin.focus();
  await begin.press("Enter");
  const event=await opened;
  expect(event.status()).toBe(200);
  const issued=await event.json();
  expect(issued.cancellationReceipt).toMatchObject({payer:paidBy,holder:paidBy,proxy:false});
  expect(issued.accountNumber==="0123456789").toBe(true);
  expect(issued.transferContent).toContain("TK");
  expect(issued.refundQrCodeUrl?.includes("acc=0123456789")).toBe(true);
  await expect(box.getByAltText("QR chuyển khoản hoàn tiền")).toHaveCount(1);
  await expect.poll(() => requestedImage === issued.refundQrCodeUrl).toBe(true);
  await expect.poll(() => box.getByAltText("QR chuyển khoản hoàn tiền").evaluate(img => (img as HTMLImageElement).naturalWidth)).toBe(128);
  expect(cashTrace(r)).toMatchObject({paid:0,journal:0});
  await page.reload();
  const debit={id:Date.now()+893,gateway:"TPBank",transactionDate:sePayTransactionDate(),
    accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,content:issued.transferContent,transferType:"out",
    transferAmount:500000,accumulated:0,referenceCode:"QA-CANCEL-"+Date.now()};
  await deliverSignedWebhook(request,debit);
  expect(cashTrace(r)).toMatchObject({paid:500000,journal:1,drawerOut:0});
  await deliverSignedWebhook(request,debit);
  expect(cashTrace(r)).toMatchObject({paid:500000,journal:1,drawerOut:0});
  const actual=await details(await desk(request),r);
  expect(actual).toMatchObject({status:"SUCCEEDED",completionMethod:"SEPAY_WEBHOOK",
    cancellationReceipt:{deliveredTo:paidBy,paid:true,result:"SEPAY_WEBHOOK"}});
  console.log("QR_PAID",r.bookingId,actual.amount,"matched once");
});
