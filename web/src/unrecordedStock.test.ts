import { describe, expect, it } from "vitest";
import { unrecordedSaleLine } from "./MerchantTools";

describe("paid sales that did not reduce stock", () => {
  it("names the items and says why", () => {
    const line = unrecordedSaleLine({
      orderId: "o-1", problem: "no_store", branchId: "b-1", createdAt: "2026-12-17T19:30:00Z",
      itemsJson: JSON.stringify([{ variantId: "v-1", item: "Cola", quantity: 2 }]),
    });
    expect(line).toContain("2 × Cola");
    expect(line).toContain("the branch has no stock store");
  });

  it("still gives the reason when the items cannot be read", () => {
    const line = unrecordedSaleLine({
      orderId: "o-2", problem: "not_enough_stock", branchId: null, createdAt: "2026-12-17T19:30:00Z", itemsJson: "not json",
    });
    expect(line).toContain("there was not enough stock recorded");
  });
});
