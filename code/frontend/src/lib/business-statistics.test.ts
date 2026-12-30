import { describe, expect, it } from "vitest";
import {
  financeWorkspaceFromQuery,
  monthToDatePreset,
  movementValues,
  suggestedStatisticsGranularity,
  statisticsPreset,
  toDateInputValue,
} from "./business-statistics";

describe("business statistics helpers", () => {
  it("separates payment channels from refunds and keeps negative or zero net receipts", () => {
    const amounts = {
      cashIncome: 30000, transferIncome: 50000, totalIncome: 80000, paymentCount: 2,
      cashRefund: 20000, transferRefund: 75000, totalRefund: 95000, refundCount: 2,
      netRevenue: -15000,
    };
    expect(movementValues("INCOME", amounts)).toEqual({ first: 30000, second: 50000, total: 80000 });
    expect(movementValues("REFUND", amounts)).toEqual({ first: 20000, second: 75000, total: 95000 });
    expect(movementValues("NET", amounts)).toEqual({ first: 80000, second: 95000, total: -15000 });
    expect(movementValues("NET", { ...amounts, cashRefund: 5000, totalRefund: 80000, netRevenue: 0 }))
      .toEqual({ first: 80000, second: 80000, total: 0 });
  });

  it("uses the hotel day for shifts spanning midnight on a device outside Vietnam", () => {
    const before = new Date("2026-12-31T16:59:59.999Z");
    const after = new Date("2026-12-31T17:00:00.000Z");
    expect(statisticsPreset(1, before).to).toBe("2026-12-31");
    expect(statisticsPreset(7, after)).toEqual({ from: "2026-12-26", to: "2027-01-01" });
    expect(monthToDatePreset(after)).toEqual({ from: "2027-01-01", to: "2027-01-01" });
  });

  it("builds an inclusive rolling period", () => {
    expect(statisticsPreset(7, new Date("2026-07-28T00:00:00+07:00"))).toEqual({
      from: "2026-07-22",
      to: "2026-07-28",
    });
  });

  it("builds month-to-date without UTC date drift", () => {
    expect(monthToDatePreset(new Date("2026-07-28T23:45:00+07:00"))).toEqual({
      from: "2026-07-01",
      to: "2026-07-28",
    });
    expect(toDateInputValue(new Date("2026-01-05T00:00:00+07:00"))).toBe("2026-01-05");
  });

  it("chooses a readable grouping for the selected reporting period", () => {
    expect(suggestedStatisticsGranularity({ from: "2026-07-01", to: "2026-07-30" })).toBe("day");
    expect(suggestedStatisticsGranularity({ from: "2026-01-01", to: "2026-04-30" })).toBe("week");
    expect(suggestedStatisticsGranularity({ from: "2025-01-01", to: "2026-01-01" })).toBe("month");
  });

  it("maps legacy finance links into the unified flat workspace", () => {
    expect(financeWorkspaceFromQuery(null)).toBe("overview");
    expect(financeWorkspaceFromQuery("overview")).toBe("overview");
    expect(financeWorkspaceFromQuery("operations")).toBe("cashier");
    expect(financeWorkspaceFromQuery("cashier")).toBe("cashier");
    expect(financeWorkspaceFromQuery("close")).toBe("overview");
  });
});
