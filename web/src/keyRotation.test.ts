import { describe, expect, it } from "vitest";
import { keyState } from "./Developer";

describe("keyState", () => {
  const now = new Date("2026-12-18T10:00:00Z");

  it("shows an active key", () => {
    expect(keyState({ revokedAt: null, expiresAt: null }, now).kind).toBe("active");
    expect(keyState({ revokedAt: null }, now).kind).toBe("active");
  });

  it("shows a rotated key as still working until its overlap ends, then replaced", () => {
    expect(keyState({ revokedAt: null, expiresAt: "2026-12-19T10:00:00Z" }, now).kind).toBe("expiring");
    expect(keyState({ revokedAt: null, expiresAt: "2026-12-18T09:59:59Z" }, now)).toEqual({ kind: "expired", label: "Replaced" });
  });

  it("puts a revoke ahead of an overlap", () => {
    expect(keyState({ revokedAt: "2026-12-18T09:00:00Z", expiresAt: "2026-12-19T10:00:00Z" }, now).kind).toBe("revoked");
  });
});
