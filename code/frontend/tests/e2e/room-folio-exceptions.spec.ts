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
  const headers = {Authorization: "Bearer " + login.accessToken};
  const write = (method: "POST" | "PATCH" | "PUT", path: string, data: unknown) =>
    request.fetch(api + path, {method, data, headers: {...headers, "Idempotency-Key": randomUUID()}});
  return {
    token: login.accessToken,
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

for (const separate of [false, true]) test("refunded folio keeps its net allocation after a new shared fee, separate=" + separate, async ({request}) => {
  const d = await folioStay(request, "QA đối trừ sau hoàn", 1, 3);
  legacyTerms(d.stay.id, 1, 100000, 0, 250000, 100000);
  const a = [d.ids[0]], b = [d.ids[1]];
  const quoteA = await d.quote(a);
  await qaData(await d.api.post(d.folios + "/payments", d.tender(a, quoteA, "CASH")));
  await qaData(await d.api.post(d.folios, {slotIds:a,command:await d.reviewed(a,quoteA)}));
  const checkout = "/api/reservations/check-out/" + d.stay.id;
  const setFee = (fee: number) => d.api.patch(checkout + "/additional-fee", {additionalFee:fee, reasonCode:"QA_ADJUSTMENT", reason:"Điều chỉnh phụ phí chung trên QA"}).then(qaData);
  await setFee(0);
  await qaData(await d.api.patch(checkout + "/refund", {refundChannel:"CASH_AT_COUNTER"}));
  const refunds = await d.api.read<{bookingId: number; refundId: string; refundVersion: number; amount: number}[]>("/api/payments/refunds/pending");
  const refund = refunds.find(r => r.bookingId === d.stay.id)!;
  expect(refund.amount).toBe(50000);
  const claim = await qaData<{refundVersion: number}>(await d.api.post(
    "/api/reservation-operations/refunds/" + refund.refundId + "/begin-cash", {version:refund.refundVersion}));
  await qaData(await d.api.patch("/api/payments/refund/" + refund.refundId + "/cash-complete",
    {confirmed:true, version:claim.refundVersion}));
  if (!separate) await qaData(await d.api.post(d.folios, {slotIds:b,command:{...d.command(await qaData<Quote>(await d.api.post(d.folios+"/quote", {slotIds:b, billingMode:"GROUP",selection:{services:[],additionalFee:0,expectedRooms:d.expectedRooms}}))), expectedTotal:100000,billingMode:"GROUP"}}));
  await setFee(100000);
  if (separate) {
    const quoteB = await d.quote(b);
    expect(quoteB.cashDue).toBe(100000);
    await qaData(await d.api.post(d.folios + "/payments", d.tender(b, quoteB, "CASH")));
    await qaData(await d.api.post(d.folios, {slotIds:b,command:await d.reviewed(b,quoteB)}));
  }
  await d.closeAndClean();
  const bill = await d.api.read<Invoice & {netSeparatelySettledAmount:number}>(d.path + "/invoice");
  expect(bill.totalAmount).toBe(150000);
  expect(bill.completedRefundAmount).toBe(50000);
  expect(bill.separatelySettledAmount).toBe(separate ? 200000 : 100000);
  expect(bill.netSeparatelySettledAmount).toBe(separate ? 150000 : 50000);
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
    {additionalFee: 100000, reasonCode: "CLEANING", reason: "Phụ phí ghi chú phòng 101"}));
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
  await qaData(await d.api.patch(commonCheckout + "/additional-fee", {additionalFee: 10000, reasonCode: "CLEANING", reason: "Phụ phí được ghi sau khi đóng phiếu thử"}));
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
    {additionalFee:100000,reasonCode:"QA_EXTRA_FEE",reason:"QA charge for second room"}));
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
  await deliverSignedWebhook(request,{id:Date.now()+701,gateway:"TPBank",transactionDate:sePayTransactionDate(),
    accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,content:"HOAN "+claim.refundCode,transferType:"out",
    transferAmount:1,accumulated:0,referenceCode:"QA-Q7-"+randomUUID()});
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
  const claim=found[0];
  expect(claim.amount).toBe(amount);
  if(claim.refundChannel==="CASH_AT_COUNTER"){
    const started=await qaData<{refundVersion:number}>(await d.api.post(
      "/api/reservation-operations/refunds/"+claim.refundId+"/begin-cash",{version:claim.refundVersion}));
    await qaData(await d.api.patch("/api/payments/refund/"+claim.refundId+"/cash-complete",
      {confirmed:true,version:started.refundVersion}));
  } else {
    expect(claim.refundChannel).toBe("MANUAL_BANK_TRANSFER");
    await qaData(await d.api.put("/api/payments/refunds/"+claim.refundId+"/recipient",
      {bankCode:"TPB",bankName:"TPBank",accountNumber:"0123456789",accountHolderName:"QA HOTEL"}));
    await deliverSignedWebhook(request,{id:Date.now()+837,gateway:"TPBank",transactionDate:sePayTransactionDate(),
      accountNumber:process.env.QA_MERCHANT_BANK_ACCOUNT,content:"HOAN "+claim.refundCode,transferType:"out",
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
  const fee=(additionalFee:number)=>d.api.patch("/api/reservations/check-out/"+d.stay.id+"/additional-fee",
    {additionalFee,reasonCode:"QA_EXTRA_FEE",reason:"Phụ phí theo căn"});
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
  await page.locator('[aria-describedby="refund-fee-help"]').fill("50000");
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
    const restored = page.waitForResponse(r => r.request().method()==="PATCH" && r.url().endsWith("/refund"));
    await page.getByRole("button", {name:"Xác nhận tạo hoàn tiền", exact:true}).click();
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
  await qaData(await d.api.patch(checkout + "/additional-fee", {additionalFee:claim.amount, reasonCode:"QA_FEE", reason:"QA phí chung"}));
  const path = "/api/payments/refunds/" + claim.refundId;
  await qaData(await d.api.patch(path + "/cancel", {reason:"QA chưa chi", recheckCheckout:true}));
  await qaData(await d.api.patch(checkout, {}));
  expect((await d.api.patch("/api/payments/refund/" + claim.refundId + "/retry", {})).ok()).toBe(false);
  expect(await pending()).toHaveLength(0);
});

test("Desk R15 replacing one dong on a legacy group does not include accepted overpayment", async ({request}) => {
  const d = await folioStay(request, "QA old", 1, 2, 0, 900000);
  const fee = (additionalFee:number) => d.api.patch("/api/reservations/check-out/" + d.stay.id + "/additional-fee",
    {additionalFee, reasonCode:"QA_FEE", reason:"QA phụ phí cũ"});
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
  await qaData(await d.api.patch("/api/reservations/check-out/" + d.stay.id + "/refund",
    {refundChannel:"CASH_AT_COUNTER", expectedRefundAmount:1, paymentRevision:view.paymentRevision, reservationVersion:view.reservationVersion}));
  expect((await pending()).map(r => r.amount)).toEqual([1]);
});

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
  try {
    await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode, user);
    await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
    await page.getByTestId("checkout-modal").getByRole("button", {name:"Nhận xử lý hoàn tiền"}).click();
    const dialog = page.locator("#dashboard-confirm-title").locator("../..");
    await expect(dialog).toBeVisible();
    await expect(dialog).toContainText(recipient.name);
    await expect(dialog).toContainText("#" + recipient.id);
    await dialog.getByRole("button", {name:"Xác nhận đã giao tiền mặt", exact:true}).click();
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
});

test("Desk R10 fee preview retains private rights and separates debt", async ({request,page}) => {
  const d = await folioStay(request, "QA An", 1, 2, 0, 1000000);
  const c = counter(d);
  await c.pay(await c.read(), 0, "CASH", 1200000);
  await c.pay(await c.read(), 1, "CASH", 800000);
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  await page.getByTestId("checkout-modal").getByRole("button", {name:"Thêm phụ phí", exact:true}).click();
  await page.locator('[aria-describedby="refund-fee-help"]').fill("50000");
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
  await qaData(await d.api.patch("/api/reservations/check-out/" + d.stay.id + "/additional-fee", {additionalFee:50000,reasonCode:"QA_EXTRA_FEE",reason:"QA phí chung"}));
  const id = claim.refundIds![0];
  const pending = (await d.api.read<BankClaim[]>("/api/payments/refunds/pending")).find(r => r.refundId === id)!;
  expect(await d.api.read(d.path + "/checkout-reconciliation")).toMatchObject({outdatedCheckoutRefundId:id});
  const start = await d.api.post("/api/reservation-operations/refunds/" + id + "/begin-cash", {version:pending.refundVersion});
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
  await qaData(await d.api.patch("/api/reservations/check-out/" + d.stay.id + "/refund", {refundChannel:"CASH_AT_COUNTER"}));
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
  await openDesk(page, "/dashboard/reservations?reservationCode=" + d.stay.reservationCode, user);
  await page.getByRole("button", {name:"Đối soát & trả phòng", exact:true}).click();
  const checkout = page.getByTestId("checkout-modal");
  await checkout.getByRole("button", {name:"Nhận xử lý hoàn tiền"}).click();
  const dialog = page.getByTestId("dashboard-confirm-modal").getByRole("dialog");
  await expect(dialog).toContainText("Người nộp gốc");
  await expect(dialog).toContainText(payer.name);
  await expect(dialog).toContainText("#" + payer.id);
  await expect(dialog).not.toContainText("Người nhận đã xác minh");
  const confirm = dialog.getByRole("button", {name:"Xác nhận đã giao tiền mặt", exact:true});
  const back = dialog.getByRole("button", {name:"Quay lại", exact:true});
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
  await end((await desk(request,user.username,user.password)).token);
  expect.soft(await notice.innerText()).toContain("427.531");
  await expect(notice).toContainText("Căn "+room.name);
});
