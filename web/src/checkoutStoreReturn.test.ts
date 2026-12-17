import { describe, expect, it } from "vitest";
import { storeOrderReturnUrl } from "./Checkout";

describe("returns to the merchant order", () => {
  it("uses the exact server-provided HTTPS order link", () => {
    expect(storeOrderReturnUrl("https://shop.example.com/order/1042")).toBe("https://shop.example.com/order/1042");
  });

  it("keeps the customer on ELEPAY when no approved link is available", () => {
    expect(storeOrderReturnUrl(null)).toBeNull();
    expect(storeOrderReturnUrl(undefined)).toBeNull();
    expect(storeOrderReturnUrl("http://shop.example.com/order/1042")).toBeNull();
  });
});
