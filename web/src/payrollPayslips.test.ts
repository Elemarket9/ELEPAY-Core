import { describe, expect, it } from "vitest";
import { payrollPayslipsMatch } from "./MerchantTools";

describe("payroll payout readiness", () => {
  const run = { id: "approved-run", totalNetPayPesewas: 30000 };
  const slip = { id: "first", payrollRunId: run.id, netPayPesewas: 15000 };

  it("requires payslips for the open run and the authorized total", () => {
    expect(payrollPayslipsMatch(run, [slip, { ...slip, id: "second" }])).toBe(true);
    expect(payrollPayslipsMatch(run, [])).toBe(false);
    expect(payrollPayslipsMatch(run, [slip])).toBe(false);
    expect(payrollPayslipsMatch(run, [{ ...slip, payrollRunId: "earlier-run", netPayPesewas: 30000 }])).toBe(false);
    expect(payrollPayslipsMatch(run, [slip, slip])).toBe(false);
  });
});
