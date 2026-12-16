import { describe, expect, it } from "vitest";
import { ACTION_LABELS, visibleTabsFor, type Duty } from "./Ops";

// As identity/Duty.java gives them out.
const MERCHANT: Duty[] = ["VIEW_MERCHANTS", "VIEW_MERCHANT_MONEY"];
const VIEWS: Duty[] = [...MERCHANT, "VIEW_FINANCE", "VIEW_RISK", "VIEW_BUSINESS", "VIEW_TECHNICAL"];
const DUTIES: Record<string, Duty[]> = {
  onboarding_officer: ["ONBOARD", "OPEN_DISPUTES", ...MERCHANT],
  support_agent: ["SUPPORT", "OPEN_DISPUTES", ...MERCHANT],
  support_supervisor: ["SUPPORT", "APPROVE_SUPPORT", "COMPLAINTS", "EDIT_HELP", "OPEN_DISPUTES", ...MERCHANT],
  technical_ops: ["CHANGE_ROUTES", "RUN_PLATFORM", "VIEW_MERCHANTS", "VIEW_TECHNICAL"],
  finance_ops: ["RESOLVE_DISPUTES", "FINANCE", "CHANGE_FINANCE_SETTINGS", ...MERCHANT, "VIEW_FINANCE", "VIEW_BUSINESS", "VIEW_TECHNICAL"],
  risk_compliance: ["SUPPORT", "COMPLAINTS", "OPEN_DISPUTES", "ONBOARD", "RISK", "CHANGE_RISK_SETTINGS", ...MERCHANT, "VIEW_RISK", "VIEW_BUSINESS", "VIEW_TECHNICAL"],
  disputes_officer: ["COMPLAINTS", "OPEN_DISPUTES", "RESOLVE_DISPUTES", ...MERCHANT],
  help_editor: ["EDIT_HELP"],
  auditor: VIEWS,
  ops_admin: ["SUPPORT", "APPROVE_SUPPORT", "COMPLAINTS", "EDIT_HELP", "OPEN_DISPUTES", "RESOLVE_DISPUTES", "ONBOARD", "FINANCE",
    "RISK", "CHANGE_ROUTES", "RUN_PLATFORM", "CHANGE_FINANCE_SETTINGS", "CHANGE_RISK_SETTINGS", "ADMINISTER", ...VIEWS],
};

const MAKER_CHECKER_ACTION_TYPES = [
  "KILL_SWITCH_CHANGE",
  "MERCHANT_UNFREEZE",
  "MODULE_ENABLE",
  "DISPUTE_RESOLUTION",
  "FEE_SCHEDULE_CHANGE",
  "CUSTODIAN_CONFIG",
  "LARGE_PAYOUT",
  "ESCROW_RELEASE",
  "FORCE_SETTLEMENT",
  "SETTLEMENT_RULE_CHANGE",
  "DESTINATION_OPS_VERIFY",
  "VELOCITY_CEILING_CHANGE",
  "PHONE_CHANGE",
  "REVENUE_SWEEP",
  "OPERATING_ACCOUNT_REGISTER",
  "KYC_TIER_CHANGE",
  "PLATFORM_SETTING_CHANGE",
  "PAYMENT_ROUTE_CHANGE",
  "FRAUD_MODEL_CHANGE",
] as const;

describe("Ops.tsx permissions and labels", () => {
  describe("visibleTabsFor", () => {
    it("fails closed with an empty tab list when permissions are null", () => {
      expect(visibleTabsFor(null)).toEqual([]);
    });

    const tabs = (role: string) => visibleTabsFor(DUTIES[role]);

    it("gives each department only its own screens", () => {
      expect(tabs("onboarding_officer")).toEqual(["Overview", "Merchant Controls", "Maker-Checker", "Onboarding", "Disputes", "Exceptions", "System Health"]);
      expect(tabs("support_agent")).toEqual(["Overview", "Customer Support", "Complaints", "Merchant Controls", "Maker-Checker", "Disputes", "Exceptions", "System Health"]);
      expect(tabs("support_supervisor")).toEqual([...tabs("support_agent"), "Help Centre"]);
      expect(tabs("technical_ops")).toEqual(["Overview", "Merchant Controls", "Maker-Checker", "Disputes", "Exceptions", "System Health", "Payment Routes"]);
      expect(tabs("finance_ops")).toEqual(["Overview", "Merchant Controls", "Maker-Checker", "Custodian Trust", "Disputes", "Reconciliation", "Exceptions", "System Health", "Payment Routes", "Settings", "Security"]);
      expect(tabs("risk_compliance")).toEqual(["Overview", "Customer Support", "Complaints", "Merchant Controls", "Maker-Checker", "Kill Switches", "Fraud", "Customer KYC", "Onboarding", "Disputes", "Exceptions", "System Health", "Payment Routes", "Settings", "Audit Integrity"]);
      expect(tabs("disputes_officer")).toEqual(["Overview", "Complaints", "Merchant Controls", "Maker-Checker", "Disputes", "Exceptions", "System Health"]);
      expect(tabs("help_editor")).toEqual(["Overview", "Exceptions", "System Health", "Help Centre"]);
      expect(tabs("auditor")).toEqual(["Overview", "Complaints", "Merchant Controls", "Maker-Checker", "Fraud", "Custodian Trust", "Disputes", "Reconciliation", "Exceptions", "System Health", "Payment Routes", "Settings", "Audit Integrity"]);
    });

    it("shows every screen to an administrator, and Staff to nobody else", () => {
      expect(tabs("ops_admin")).toHaveLength(20);
      for (const role of Object.keys(DUTIES)) expect(tabs(role).includes("Staff")).toBe(role === "ops_admin");
    });
  });

  describe("ACTION_LABELS", () => {
    it("covers all MakerCheckerService.ACTION_TYPES with non-empty human-readable labels", () => {
      for (const actionType of MAKER_CHECKER_ACTION_TYPES) {
        const label = ACTION_LABELS[actionType];
        expect(typeof label).toBe("string");
        expect(label.trim().length).toBeGreaterThan(0);
        expect(label).not.toBe(actionType);
      }
      expect(Object.keys(ACTION_LABELS).sort()).toEqual([...MAKER_CHECKER_ACTION_TYPES].sort());
    });
  });
});

describe("merchant onboarding description", () => {
  it("explains marketplace auto-onboarding, ops review and waiting states", async () => {
    const { describeOnboarding, screeningLabel } = await import("./Ops");
    expect(describeOnboarding({ status: "active", reviewed_by: "partner-attestation:abc", reviewed_at: null, managed_by_marketplace: "Jumia" }))
      .toBe("Auto-onboarded by marketplace Jumia");
    expect(describeOnboarding({ status: "active", reviewed_by: "kofi@elepay.gh", reviewed_at: null, managed_by_marketplace: null }))
      .toBe("Reviewed by kofi@elepay.gh");
    expect(describeOnboarding({ status: "pending_review", reviewed_by: null, reviewed_at: null, managed_by_marketplace: "Jumia" }))
      .toBe("Waiting for Jumia to attest, or for ops review");
    expect(describeOnboarding({ status: "pending_review", reviewed_by: null, reviewed_at: null, managed_by_marketplace: null }))
      .toBe("Waiting for ops review");
    expect(screeningLabel({ kind: "pep_screening_failed", status: "open", detail: "high", created_at: "" }))
      .toBe("Onboarding screening could not complete");
  });
});
