import { beforeEach, describe, expect, it, vi } from "vitest";
import { readDashboard } from "./dashboard-data";

const get = vi.hoisted(() => vi.fn());
vi.mock("@/lib/api", () => ({ cachedGet: get }));

const day = "2027-01-02";
const summary = "/api/operations/summary";
const attention = "/api/operations/attention";
const money = `/api/admin/statistics/money?from=${day}&to=${day}&granularity=day`;
const shift = "/api/accounting/cashier-shifts/current";
const ok = (data: unknown) => ({ data: { success: true, data } });

describe("dashboard reads", () => {
  let responses: Record<string, unknown>;
  beforeEach(() => {
    responses = {
      [summary]: ok({ arrivalsToday: 0, totalRooms: 0 }),
      [attention]: ok({ items: [], total: 0 }),
      [money]: ok({ totals: { totalIncome: 0 } }),
      [shift]: { data: { success: true } },
    };
    get.mockImplementation(async (path: string) => responses[path]);
  });

  it("accepts real zeros, an empty queue and no open shift", async () => {
    const panels = await readDashboard("STAFF", day, false, vi.fn());
    expect(panels.summary).toEqual({ status: "ready", data: { arrivalsToday: 0, totalRooms: 0 } });
    expect(panels.attention).toEqual({ status: "ready", data: [] });
    expect(panels.workspace).toEqual({ status: "ready", data: { role: "STAFF", shift: null } });
    expect(get.mock.calls.map(([url]) => url).sort()).toEqual([summary, attention, shift].sort());
  });

  it.each([
    { label: "missing data", value: ok(null) },
    { label: "inconsistent total", value: ok({ items: [], total: 1 }) },
    { label: "invalid item", value: ok({ items: [null] }) },
    { label: "failed envelope", value: { data: { success: false, data: { items: [] } } } },
  ])("does not report an empty queue for $label", async ({ value }) => {
    responses[attention] = value;
    const result = await readDashboard("ADMIN", day, false, vi.fn());
    expect(result.attention).toEqual({ status: "error" });
    expect(result.summary.status).toBe("ready");
    expect(result.workspace.status).toBe("ready");
  });

  it("does not turn a rejected summary or broken shift into zero or closed", async () => {
    get.mockImplementation(async (url: string) => {
      if (url === summary) throw new Error("offline");
      return url === shift ? { data: {} } : responses[url];
    });
    const result = await readDashboard("STAFF", day, true, vi.fn());
    expect(result.summary.status).toBe("error");
    expect(result.workspace.status).toBe("error");
    expect(result.attention.status).toBe("ready");
  });

  it("isolates incomplete payloads from other panels", async () => {
    responses[summary] = ok({});
    responses[money] = ok({ totals: {} });
    const result = await readDashboard("ADMIN", day, false, vi.fn());
    expect(result.summary.status).toBe("error");
    expect(result.workspace.status).toBe("error");
    expect(result.attention.status).toBe("ready");
  });

  it.each([true, false])("only publishes individual panels during the first load (refresh=%s)", async refresh => {
    let finish!: (value: unknown) => void;
    responses[money] = new Promise(resolve => { finish = resolve; });
    const publish = vi.fn();
    const batch = readDashboard("ADMIN", day, refresh, publish);
    await vi.waitFor(() => expect(publish).toHaveBeenCalledTimes(refresh ? 0 : 2));
    finish(ok({ totals: { totalIncome: 500000 } }));
    const result = await batch;
    expect(result.workspace).toMatchObject({ status: "ready", data: { role: "ADMIN", money: { day, totalIncome: 500000 } } });
    expect(publish).toHaveBeenCalledTimes(refresh ? 0 : 3);
    expect(get.mock.calls.map(([url]) => url).sort()).toEqual([money, summary, attention].sort());
    for (const [, options] of get.mock.calls) {
      expect(options.force).toBe(refresh);
      expect(options.config.timeout).toBeGreaterThan(0);
    }
  });
});
