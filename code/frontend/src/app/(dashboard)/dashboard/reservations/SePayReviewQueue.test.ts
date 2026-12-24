import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { SePayReviewQueue } from "./SePayReviewQueue";

vi.mock("@/components/i18n/LanguageProvider", () => ({
  useLanguage: () => ({ localize: (viText: string) => viText, localeTag: "vi-VN" }),
}));
vi.mock("@/lib/api", () => ({ apiClient: {}, getApiErrorStatus: vi.fn() }));
beforeEach(() => { vi.stubGlobal("React", React); });
afterEach(() => { vi.unstubAllGlobals(); });

type Queue = React.ComponentProps<typeof SePayReviewQueue>["queue"];
const empty = { items: [], total: 0, pages: 0 };

function render(result: Queue["result"], q = "", error?: number) {
  return renderToStaticMarkup(React.createElement(SePayReviewQueue, {
    queue: { result, filter: { q, page: 0 }, error, change: vi.fn(), reload: vi.fn() },
    isAdmin: false, isActionLoading: false, openSePayAction: vi.fn(),
  }));
}

it("keeps the dashboard clear until a pending review exists", () => {
  expect(render(undefined)).toBe("");
  expect(render(empty)).toBe("");
  expect(render(empty, "  ")).toBe("");
});

it("shows the review and its actions when a transfer is pending", () => {
  const items = [{ eventId: "qa-1", providerEventId: "BANK-01", transferType: "in" }];
  const html = render({ items, total: 1, pages: 1 });
  expect(html).toContain("BANK-01");
  expect(html).toContain("Ghép giao dịch");
});

it("keeps search and reset available when the filter misses", () => {
  const html = render(empty, "unknown");
  expect(html).toContain("Không tìm thấy giao dịch phù hợp.");
  expect(html).toContain("Xóa lọc");
});

it("keeps the search input mounted while clearing a filter", () => {
  expect(render(null)).toContain('type="search"');
});

it("distinguishes a failed load from an empty queue and offers retry", () => {
  const html = render(undefined, "", 503);
  expect(html).toContain('role="alert"');
  expect(html).toContain("Thử lại");
  expect(html).not.toContain("sepay-review-title");
});
