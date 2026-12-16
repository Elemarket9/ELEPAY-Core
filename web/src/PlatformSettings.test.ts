import { describe, expect, it } from "vitest";
import { formatSettingValue, groupByArea, type SettingRow } from "./PlatformSettings";

const row = (key: string, area: string): SettingRow => ({
  setting: {
    key, area, label: key, description: "", unit: "count", defaultValue: "1", value: "1",
    version: 0, updatedBy: null, updatedAt: null,
  },
  pending: null,
  canPropose: true,
});

describe("PlatformSettings helpers", () => {
  it("shows amounts in cedis and rates as percentages, keeping the stored value visible", () => {
    expect(formatSettingValue("pesewas", "100000")).toContain("1,000.00");
    expect(formatSettingValue("pesewas", "100000")).toContain("(100000)");
    expect(formatSettingValue("bps", "1350")).toBe("13.5% (1350 bps)");
    expect(formatSettingValue("percent", "125")).toBe("125%");
    expect(formatSettingValue("factor", "5.0")).toBe("5.0×");
    expect(formatSettingValue("text", "49000:0,*:3500")).toBe("49000:0,*:3500");
  });

  it("groups settings by area in a stable order", () => {
    const groups = groupByArea([row("b.one", "Risk"), row("a.one", "Payroll (Ghana)"), row("b.two", "Risk")]);
    expect(groups.map(([area]) => area)).toEqual(["Payroll (Ghana)", "Risk"]);
    expect(groups[1][1].map((r) => r.setting.key)).toEqual(["b.one", "b.two"]);
  });
});
