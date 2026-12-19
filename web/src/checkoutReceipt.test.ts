import { describe, expect, it, vi } from "vitest";

// The UI can have a different default currency than the actual checkout returned by the API.
vi.mock("./config", async (importOriginal) => {
  const original = await importOriginal<typeof import("./config")>();
  return { ...original, config: { ...original.config, defaultCurrency: "USD", defaultCurrencySymbol: "US$" } };
});

import { checkoutTotalLabel, formatSplitReceipt } from "./Checkout";

const completed = {
  reference: "checkout-test",
  collector: "Test merchant",
  description: null,
  status: "paid",
  currency: "GHS",
  lines: [{ merchant: "Test merchant", kind: "sale", description: "Test item", amount: 5000 }],
  subtotal: 5000,
  methods: [{ method: "card", fee: 50, total: 5050 }],
  expiresAt: "2026-11-24T12:00:00Z",
  paidAt: "2026-11-24T01:00:00Z",
};

describe("checkout itemized receipt accuracy", () => {
  it("uses the currency from the authoritative checkout even when the UI default differs", () => {
    const receipt = formatSplitReceipt(completed, 50, 5050);
    expect(receipt).toContain("GH₵50.50");
    expect(receipt).toContain("GH₵50.00");
    expect(receipt).toContain("GH₵0.50");
    expect(receipt).not.toContain("US$");
  });

  it("does not invent an authorization endorsement", () => {
    expect(formatSplitReceipt(completed, 50, 5050)).not.toMatch(/Authorized by Bank of Ghana/i);
  });

  it("will not create a paid receipt from an unconfirmed checkout snapshot", () => {
    expect(() => formatSplitReceipt({ ...completed, status: "processing", paidAt: null }, 50, 5050))
      .toThrow(/receipt.*available/i);
  });

  it("will not substitute the download time for an unavailable payment time", () => {
    for (const paidAt of [null, "invalid-date"]) {
      expect(() => formatSplitReceipt({ ...completed, paidAt }, 50, 5050)).toThrow(/receipt.*available/i);
    }
  });
});

it("labels the checkout total as paid only after confirmation", () => {
  expect(checkoutTotalLabel("paid")).toBe("Total paid");
  expect(checkoutTotalLabel("pending")).toBe("Total due");
  expect(checkoutTotalLabel(undefined)).toBe("Total due");
});

it("does not show confirmed, in-flight, or closed checkouts as asking for another payment", () => {
  expect(checkoutTotalLabel("processing")).toBe("Amount awaiting confirmation");
  for (const status of ["expired", "cancelled"]) {
    expect(checkoutTotalLabel(status)).toBe("Original order amount");
  }
});
