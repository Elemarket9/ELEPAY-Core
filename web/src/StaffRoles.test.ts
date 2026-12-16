import { describe, expect, it } from "vitest";
import { byDepartment, rolesToSave } from "./StaffRoles";

describe("staff roles", () => {
  it("groups roles by department in the server's order and removes access when nothing is ticked", () => {
    const role = (code: string, department: string) => ({ code, department, title: code, assignable: true, duties: [] });
    expect(byDepartment([role("a", "Support"), role("b", "Finance"), role("c", "Support")]).map(([d, r]) => [d, r.map((x) => x.code)]))
      .toEqual([["Support", ["a", "c"]], ["Finance", ["b"]]]);
    expect(rolesToSave([])).toEqual(["user"]);
    expect(rolesToSave(["auditor"])).toEqual(["auditor"]);
  });
});
