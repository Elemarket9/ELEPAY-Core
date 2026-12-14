import { describe, expect, it } from "vitest";
import { ASSIGNABLE_ROLES, canEditAccount, canHandOverTo, rolesToSave, type TeamAccount } from "./TeamPanel";

const row = (roles: string[], extra: Partial<TeamAccount> = {}): TeamAccount => ({
  id: "1", fullName: "Ama", email: "ama@elepay.gh", phone: "+233", roles, status: "active", ...extra,
});

describe("TeamPanel rules", () => {
  it("never offers main_admin as an assignable role", () => {
    expect(ASSIGNABLE_ROLES).not.toContain("main_admin");
  });

  it("lets ops admins edit staff but only the main admin edit the main admin", () => {
    expect(canEditAccount(row(["finance_ops"]), true, false)).toBe(true);
    expect(canEditAccount(row(["ops_admin", "main_admin"]), true, false)).toBe(false);
    expect(canEditAccount(row(["ops_admin", "main_admin"]), true, true)).toBe(true);
    expect(canEditAccount(row(["finance_ops"]), false, false)).toBe(false);
  });

  it("keeps main_admin and ops_admin on the main admin whatever is ticked", () => {
    expect(rolesToSave(row(["ops_admin", "main_admin"]), ["finance_ops"])).toEqual(["ops_admin", "finance_ops", "main_admin"]);
    expect(rolesToSave(row(["ops"]), ["main_admin", "ops"])).toEqual(["ops"]);
    expect(rolesToSave(row(["ops"]), [])).toEqual(["user"]);
  });

  it("hands main admin only to another active ops admin", () => {
    expect(canHandOverTo(row(["ops_admin"]), "me@elepay.gh", true)).toBe(true);
    expect(canHandOverTo(row(["ops_admin"]), "me@elepay.gh", false)).toBe(false);
    expect(canHandOverTo(row(["finance_ops"]), "me@elepay.gh", true)).toBe(false);
    expect(canHandOverTo(row(["ops_admin"], { status: "suspended" }), "me@elepay.gh", true)).toBe(false);
    expect(canHandOverTo(row(["ops_admin"]), "AMA@elepay.gh", true)).toBe(false);
    expect(canHandOverTo(row(["ops_admin", "main_admin"]), "me@elepay.gh", true)).toBe(false);
  });
});
