import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import CheckoutTenderActions from "./CheckoutTenderActions";

vi.mock("@/components/i18n/LanguageProvider", () => ({
  useLanguage: () => ({ localize: (viText: string) => viText }),
}));

beforeEach(() => { vi.stubGlobal("React", React); });
afterEach(() => { vi.unstubAllGlobals(); });

const actions = { disabled: false, onCash: vi.fn(), onQr: vi.fn() };

it("keeps the original shared tender labels when the caller supplies no overrides", () => {
  const html = renderToStaticMarkup(React.createElement(CheckoutTenderActions, actions));
  expect(html).toContain(">Thu tiền mặt</button>");
  expect(html).toContain(">Tạo QR</button>");
  expect(html).not.toContain("disabled=");
});

it("allows a custom QR label and keeps QR available while cash is blocked", () => {
  const html = renderToStaticMarkup(React.createElement(CheckoutTenderActions, {
    ...actions, pending: true, qrLabel: "Thanh toán QR",
  }));
  expect(html).toMatch(/<button [^>]*disabled=[^>]*>Thu tiền mặt<\/button>/);
  expect(html).toContain(">Thanh toán QR</button>");
  expect(html.match(/disabled=/g)).toHaveLength(1);
});
