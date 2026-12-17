import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { bankInstructionState, TemporaryBankTransfer } from "./BankTransferInstructions";
import { checkoutMethodLabel, resolveInitialMethod } from "./Checkout";

const expiresAt = "2030-07-05T10:05:00Z";
const instructions = { bankName: "Test bank", accountName: "Order collection", accountNumber: "0123456789", expiresAt };
const beforeExpiry = Date.parse("2030-07-05T10:04:30Z");

describe("temporary bank transfer checkout", () => {
  it("labels the method only when advertised and preserves selected bank on refresh", () => {
    expect(checkoutMethodLabel("bank")).toBe("Bank transfer");
    expect(resolveInitialMethod([{ method: "momo" }], "bank")).toBe("momo");
    expect(resolveInitialMethod([{ method: "momo" }, { method: "bank" }], "bank")).toBe("bank");
  });

  it("shows provider-supplied bank details, the exact transfer amount and checkout reference", () => {
    const clock = vi.spyOn(Date, "now").mockReturnValue(beforeExpiry);
    try {
      const markup = renderToStaticMarkup(createElement(TemporaryBankTransfer, {
        instructions, total: 12000, currency: "GHS", reference: "order-test-reference",
      }));
      expect(markup).toContain("Test bank");
      expect(markup).toContain("Order collection");
      expect(markup).toContain("0123456789");
      expect(markup).toContain("order-test-reference");
      expect(markup).toContain("120.00");
      expect(markup).toContain(expiresAt);
      expect(markup).toContain("Copy account number");
      expect(markup).not.toContain("Payment received");
    } finally {
      clock.mockRestore();
    }
  });

  it("does not show account details while issuing or when the payment window has ended", () => {
    expect(bankInstructionState(undefined, beforeExpiry)).toBe("preparing");
    expect(bankInstructionState({ ...instructions, accountNumber: "no-number" }, beforeExpiry)).toBe("preparing");
    expect(bankInstructionState({ ...instructions, expiresAt: "invalid" }, beforeExpiry)).toBe("preparing");
    expect(bankInstructionState(instructions, Date.parse(expiresAt))).toBe("expired");
    const clock = vi.spyOn(Date, "now").mockReturnValue(Date.parse(expiresAt));
    try {
      const markup = renderToStaticMarkup(createElement(TemporaryBankTransfer, {
        instructions, total: 12000, currency: "GHS", reference: "order-test-reference",
      }));
      expect(markup).toContain("Transfer window ended");
      expect(markup).toContain("check payment status");
      expect(markup).not.toContain("0123456789");
      expect(markup).not.toContain("Copy account number");
      expect(markup).not.toContain("Payment received");
    } finally {
      clock.mockRestore();
    }
  });
});
