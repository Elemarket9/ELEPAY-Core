import { describe, expect, it } from "vitest";
import { lockedProductFields, newProductDraft } from "./MerchantTools";

describe("adding a product with opening stock", () => {
  let n = 0;
  const key = () => `key-${++n}-abcdefgh`;

  it("gives each step its own retry key and a SKU fixed for the whole attempt", () => {
    const draft = newProductDraft(key);
    expect(new Set([draft.productKey, draft.variantKey, draft.stockKey]).size).toBe(3);
    expect(draft.sku).toMatch(/^SKU-/);
    expect(lockedProductFields(draft)).toEqual({ product: false, variant: false, stock: false, started: false });
    expect(lockedProductFields(null).started).toBe(false);
  });

  it("locks the inputs of steps that were saved or may have been saved", () => {
    const draft = newProductDraft(key);
    expect(lockedProductFields({ ...draft, pending: { product: true } })).toEqual(
      { product: true, variant: false, stock: false, started: true });
    expect(lockedProductFields({ ...draft, productId: "p", pending: { variant: true } })).toEqual(
      { product: true, variant: true, stock: false, started: true });
    expect(lockedProductFields({ ...draft, productId: "p", variantId: "v", pending: { stock: true } })).toEqual(
      { product: true, variant: true, stock: true, started: true });
  });
});
