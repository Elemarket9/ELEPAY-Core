import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { activeBankQrPayload, bankInstructionState, TemporaryBankTransfer } from "./BankTransferInstructions";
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
      expect(markup).not.toContain("Bank transfer payment QR code");
      expect(markup).not.toContain("Payment received");
    } finally {
      clock.mockRestore();
    }
  });

  it("accepts only a current, bounded partner QR payload; never derives one from manual details", () => {
    const syntheticPayload = "000201SYNTHETIC-TEST-PAYLOAD";
    expect(activeBankQrPayload(instructions, "GHS", beforeExpiry)).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: syntheticPayload }, "GHS", beforeExpiry)).toBe(syntheticPayload);
    expect(activeBankQrPayload({ ...instructions, qrPayload: syntheticPayload }, "USD", beforeExpiry)).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: syntheticPayload }, "GHS", Date.parse(expiresAt))).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: "000201" + "x".repeat(507) }, "GHS", beforeExpiry)).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: "not-emv" }, "GHS", beforeExpiry)).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: "  " }, "GHS", beforeExpiry)).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: syntheticPayload + "\n" }, "GHS", beforeExpiry)).toBeNull();
    expect(activeBankQrPayload({ ...instructions, qrPayload: "000201unsupported™" }, "GHS", beforeExpiry)).toBeNull();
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
