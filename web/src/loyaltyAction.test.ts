import { describe, expect, it } from "vitest";
import { loyaltyActionBody } from "./MerchantTools";

describe("loyalty update quantities", () => {
  it("uses minor units for a purchase rather than the input text", () => {
    expect(loyaltyActionBody("purchase", "30")).toEqual({ amountPesewas: 3000 });
    expect(loyaltyActionBody("purchase", "30.00")).toEqual({ amountPesewas: 3000 });
    expect(loyaltyActionBody("purchase", "-1")).toBeNull();
  });
  it("sends only exactly representable positive whole points", () => {
    expect(loyaltyActionBody("redeem", " 20 ")).toEqual({ points: 20 });
    for (const value of ["0", "1.5", "1e3", "9007199254740993"]) {
      expect(loyaltyActionBody("redeem", value)).toBeNull();
    }
  });
});
