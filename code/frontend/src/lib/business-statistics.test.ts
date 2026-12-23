import { describe, expect, it } from "vitest";
import {
  financeWorkspaceFromQuery,
  monthToDatePreset,
  suggestedStatisticsGranularity,
  statisticsPreset,
  toDateInputValue,
} from "./business-statistics";

describe("business statistics helpers", () => {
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
