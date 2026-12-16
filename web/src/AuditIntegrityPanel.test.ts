import { describe, expect, it } from "vitest";
import { auditIntegrityLabel } from "./AuditIntegrityPanel";

describe("audit integrity status", () => {
  const report = { valid: true, entriesVerified: 2, failure: null, chainHead: "head", checkpoints: [] };
  const check = { id: "checkpoint", lastEntryId: 2, signatureVersion: 2, keyTrusted: true, signatureValid: true, chainMatches: true };

  it("does not call an unsigned audit chain verified", () => {
    expect(auditIntegrityLabel(report)).toBe("No signed checkpoint verified");
    expect(auditIntegrityLabel({ ...report, entriesVerified: 0 })).toBe("No audit entries yet");
  });

  it("requires a trusted signature and matching chain", () => {
    expect(auditIntegrityLabel({ ...report, checkpoints: [check] })).toBe("Audit integrity verified");
    expect(auditIntegrityLabel({ ...report, checkpoints: [{ ...check, keyTrusted: false }] })).toBe("Audit integrity check failed");
    expect(auditIntegrityLabel({ ...report, valid: false })).toBe("Audit integrity check failed");
  });
});
