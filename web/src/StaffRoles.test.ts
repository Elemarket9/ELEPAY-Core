import { describe, expect, it } from "vitest";
import { byDepartment, canReceiveMainAdmin, rolesToSave } from "./StaffRoles";

describe("staff roles", () => {
  it("groups roles by department in the server's order and removes access when nothing is ticked", () => {
    const role = (code: string, department: string) => ({ code, department, title: code, assignable: true, duties: [] });
    expect(byDepartment([role("a", "Support"), role("b", "Finance"), role("c", "Support")]).map(([d, r]) => [d, r.map((x) => x.code)]))
      .toEqual([["Support", ["a", "c"]], ["Finance", ["b"]]]);
    expect(rolesToSave([])).toEqual(["user"]);
    expect(rolesToSave(["auditor"])).toEqual(["auditor"]);
  });

  it("lets only the main administrator hand the role on, and only to another working administrator", () => {
    const admin = { roles: ["ops_admin"], status: "active" };
    expect(canReceiveMainAdmin(admin, true)).toBe(true);
    expect(canReceiveMainAdmin(admin, false)).toBe(false);
    expect(canReceiveMainAdmin({ ...admin, status: "suspended" }, true)).toBe(false);
    expect(canReceiveMainAdmin({ ...admin, roles: ["support_agent"] }, true)).toBe(false);
    expect(canReceiveMainAdmin({ ...admin, roles: ["ops_admin", "main_admin"] }, true)).toBe(false);
  });
});
