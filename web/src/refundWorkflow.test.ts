import { describe, expect, it } from "vitest";
import { canRequestRefund, canRetryRefund, refundRequestNotice, refundRetryNotice } from "./refundWorkflow";

describe("merchant refund workflow", () => {
  it("allows a captured sale before settlement but not a processing payment or exhausted balance", () => {
    const line = { paidAt: "2026-12-19T04:00:00Z", status: "pending_settlement", amount: 2_500, refunded: 0, disputed: 0 };
    expect(canRequestRefund(line)).toBe(true);
    expect(canRequestRefund({ ...line, status: "processing", paidAt: null })).toBe(false);
    expect(canRequestRefund({ ...line, status: "processing" })).toBe(false);
    expect(canRequestRefund({ ...line, status: "disputed", refunded: 2_000, disputed: 500 })).toBe(false);
    expect(canRequestRefund({ ...line, status: "partially_refunded_settled", refunded: 2_000 })).toBe(true);
  });

  it("only offers retry on failed rail refunds, as the retry endpoint requires", () => {
    expect(canRetryRefund({ status: "failed", destination: "rail" })).toBe(true);
    expect(canRetryRefund({ status: "failed", destination: "wallet" })).toBe(false);
    for (const status of ["pending", "completed", "returned"]) {
      expect(canRetryRefund({ status, destination: "rail" })).toBe(false);
    }
  });

  it("distinguishes requesting a refund from completing it", () => {
    expect(refundRequestNotice("RF-1", "pending")).toMatch(/requested.*latest status/);
    expect(refundRequestNotice("RF-1", "completed")).toEqual("Refund RF-1 completed.");
    expect(refundRequestNotice("RF-1", "failed")).not.toMatch(/completed/);
  });

  it("reports the status returned by the retry endpoint instead of always claiming resubmission", () => {
    expect(refundRetryNotice("RF-1", "completed")).toEqual("Refund RF-1 completed.");
    expect(refundRetryNotice("RF-1", "pending")).toMatch(/processing/);
    expect(refundRetryNotice("RF-1", "failed")).toMatch(/still marked failed/);
    expect(refundRetryNotice("RF-1", "unknown")).toMatch(/Refresh/);
  });
});
