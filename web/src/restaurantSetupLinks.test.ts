import { describe, expect, it } from "vitest";
import { kitchenPairingLink, readKitchenPairing, waiterInviteLink, waiterInviteToken } from "./restaurantSetupLinks";
import { taxBpsFrom } from "./RestaurantSetup";

const origin = "https://elepay.example";
describe("restaurant setup links", () => {
  it("keeps invitation and kitchen secrets in same-origin fragments, not paths or queries", () => {
    const token = "A".repeat(43);
    const waiter = new URL(waiterInviteLink(origin, token));
    expect([waiter.origin, waiter.pathname, waiter.search]).toEqual([origin, "/merchant/waiter-invite", ""]);
    expect(waiterInviteToken(waiter.hash)).toBe(token);
    const kitchen = new URL(kitchenPairingLink(origin, "001234", "000123"));
    expect([kitchen.origin, kitchen.pathname, kitchen.search]).toEqual([origin, "/kitchen", ""]);
    expect(readKitchenPairing(kitchen.hash)).toEqual({merchantCode:"001234",code:"000123"});
  });
  it("rejects malformed or incomplete data", () => {
    expect(readKitchenPairing("#merchant=012345&pair=01234x")).toBeNull();
    expect(readKitchenPairing("#merchant=012345")).toBeNull();
    expect(waiterInviteToken("#invite=abc")).toBeNull();
    expect(() => waiterInviteLink(origin, "../secret")).toThrow();
    expect(() => kitchenPairingLink(origin, "xyz", "123456")).toThrow();
  });
});

it("reads a typed tax rate exactly and refuses anything unclear", () => {
  expect(taxBpsFrom("15")).toBe(1500);
  expect(taxBpsFrom("21.9")).toBe(2190);
  expect(taxBpsFrom("0.07")).toBe(7);
  for (const bad of ["", "51", "12,5", "-1", "1e1", "5.123"]) expect(taxBpsFrom(bad)).toBeNull();
});
