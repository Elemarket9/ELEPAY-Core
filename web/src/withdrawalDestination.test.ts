import { describe, expect, it } from "vitest";
import { selectedWithdrawalDestination, withdrawalDestinationStatus } from "./withdrawalDestination";

const now = Date.parse("2026-12-19T05:00:00Z");
const first = { id: "first", verification: "verified", oobVerificationStatus: "confirmed" };
const other = { ...first, id: "other" };

describe("merchant withdrawal destination", () => {
  it("never chooses a default, even with just one verified account", () => {
    expect(selectedWithdrawalDestination([first], "", now)).toBeUndefined();
  });

  it("keeps the merchant's choice if the list is reordered or refreshed", () => {
    expect(selectedWithdrawalDestination([first, other], "other", now)).toEqual(other);
    expect(selectedWithdrawalDestination([other, first], "other", now)).toEqual(other);
  });

  it("never substitutes another account if the chosen one disappears or becomes unavailable", () => {
    expect(selectedWithdrawalDestination([other], "first", now)).toBeUndefined();
    for (const changed of [
      { ...first, verification: "unverified" },
      { ...first, oobVerificationStatus: "pending_oob" },
      { ...first, coolingOffUntil: "2026-12-19T06:00:00Z" },
      { ...first, coolingOffUntil: "unrecognized time" },
    ]) {
      expect(selectedWithdrawalDestination([other, changed], "first", now)).toBeUndefined();
    }
  });

  it("allows the chosen account at the exact end of its valid cooling-off period", () => {
    const chosen = { ...first, coolingOffUntil: "2026-12-19T05:00:00Z" };
    expect(withdrawalDestinationStatus(chosen, now - 1)).toBe("cooling-off active");
    expect(selectedWithdrawalDestination([chosen], "first", now)).toEqual(chosen);
  });
});
