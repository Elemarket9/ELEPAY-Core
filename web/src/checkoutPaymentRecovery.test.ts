import { describe, expect, it } from "vitest";
import { unconfirmedCheckoutAttempt } from "./Checkout";

describe("checkout after a lost payment response", () => {
  const pending = { reference: "order", priorAttemptId: "prior" };

  it("keeps waiting on an early open read, including an older failed attempt", () => {
    expect(unconfirmedCheckoutAttempt(pending, { reference: "order", status: "open", railStatus: null })).toBe(true);
    expect(unconfirmedCheckoutAttempt(pending, {
      reference: "order", status: "open", railStatus: "failed", attemptId: "prior",
    })).toBe(true);
  });

  it("recognises a new final attempt or follow-up processing as an actual outcome", () => {
    expect(unconfirmedCheckoutAttempt(pending, {
      reference: "order", status: "open", railStatus: "failed", attemptId: "new",
    })).toBe(false);
    expect(unconfirmedCheckoutAttempt(pending, { reference: "order", status: "processing", railStatus: "unknown" })).toBe(false);
    expect(unconfirmedCheckoutAttempt(pending, { reference: "order", status: "paid", railStatus: "succeeded" })).toBe(false);
  });
});
