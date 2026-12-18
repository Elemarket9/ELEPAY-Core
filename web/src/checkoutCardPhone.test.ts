import { expect, test } from "vitest";
import { cardPaymentBody } from "./Checkout";

test("unbound card checkouts never send a phone number", () => {
  expect(cardPaymentBody(false, "024 123 4567")).toEqual({ method: "card" });
});

test("bound card checkouts send a normalized number, not a mobile money network", () => {
  expect(cardPaymentBody(true, "024 123 4567")).toEqual({ method: "card", phone: "233241234567" });
});

test("bound card checkouts reject missing or invalid phone input before submitting", () => {
  for (const phone of ["", "invalid"]) {
    expect(() => cardPaymentBody(true, phone)).toThrow("Enter the phone number associated with this checkout.");
  }
});
