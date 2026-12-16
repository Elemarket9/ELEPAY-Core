import { describe, expect, it } from "vitest";
import { describeRoute, percentToBps, routeName } from "./PaymentRoutes";

describe("payment routes", () => {
  it("tells the approver exactly what will apply", () => {
    const route = { channel: "momo", network: "net-a", mainRail: "hub-a", backupRail: "hub-b", costBps: 150, costFixed: 50, enabled: true };
    expect(describeRoute(route)).toContain("Main hub-a, backup hub-b, cost 1.5% + ");
    expect(describeRoute({ ...route, backupRail: null })).toContain("no backup");
    expect(describeRoute({ ...route, enabled: false })).toBe("Switch this route off");
    expect(routeName("momo", "net-a")).toBe("Mobile money · net-a");
    expect(routeName("card", "card")).toBe("Card");
  });

  it("converts percentages exactly and refuses anything else", () => {
    expect(percentToBps("1.15")).toBe(115);
    expect(percentToBps("0")).toBe(0);
    expect(percentToBps("100")).toBe(10000);
    for (const bad of ["", "-1", "1.234", "100.01", "1e2", "abc"]) expect(percentToBps(bad)).toBeNull();
  });
});
