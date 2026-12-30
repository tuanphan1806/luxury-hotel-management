import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import CheckoutTenderDialog from "./CheckoutTenderDialog";

vi.mock("@/components/i18n/LanguageProvider", () => ({
  useLanguage: () => ({ localize: (label: string) => label }),
}));
vi.mock("@/components/UI/ViewportModal", () => ({
  default: ({ children }: { children: React.ReactNode }) => children,
}));
beforeEach(() => { vi.stubGlobal("React", React); });
afterEach(() => { vi.unstubAllGlobals(); });

function receipt(amount: number, selectedCredit: number) {
  const props = {
    tender: { method: "SEPAY" as const, operator: "ADMIN:1" },
    busy: false, paid: 0, due: 900000 - selectedCredit, pending: amount, selectedCredit,
    scopeLabel: "Căn 101", onCancel: vi.fn(), onConfirm: vi.fn(),
  };
  return renderToStaticMarkup(React.createElement(CheckoutTenderDialog, props));
}

it("shows overpayment when no credit can be released", () => {
  expect(receipt(1000000, 0)).toMatch(/trả trước dư 100.000/);
});

it("releases unused common credit before showing a private surplus", () => {
  expect(receipt(700000, 300000)).toContain("khách đã thanh toán đủ");
  expect(receipt(1000000, 300000)).toMatch(/trả trước dư 100.000/);
  expect(receipt(700000, 300000)).toMatch(/700.000[^<]+Căn 101<\/button>/);
});
