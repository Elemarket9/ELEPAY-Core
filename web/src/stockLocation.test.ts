import { describe, expect, it } from "vitest";
import { stockLocation } from "./MerchantTools";

describe("inventory stock location", () => {
  const main = { id: "main", code: "MAIN", name: "Main store", isActive: true };
  const branch = { id: "branch", code: "BR", name: "Branch store", isActive: true };
  const closed = { ...main, isActive: false };

  it("requires an explicit choice when multiple locations can be used", () => {
    expect(stockLocation([main, branch], "")).toBeNull();
    expect(stockLocation([branch, main], "branch")).toBe("branch");
    expect(stockLocation([closed, branch], "main")).toBeNull();
  });

  it("only selects a single active location from a successful read", () => {
    expect(stockLocation([closed, branch], "")).toBe("branch");
    expect(stockLocation([closed], "")).toBeNull();
    expect(stockLocation(null, "")).toBeNull();
    expect(stockLocation([], "")).toBeNull();
  });
});
