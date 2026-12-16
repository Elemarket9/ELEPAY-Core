package com.elepay.identity;

import static com.elepay.identity.StaffRole.AUDITOR;
import static com.elepay.identity.StaffRole.DISPUTES_OFFICER;
import static com.elepay.identity.StaffRole.FINANCE_OPS;
import static com.elepay.identity.StaffRole.HELP_EDITOR;
import static com.elepay.identity.StaffRole.ONBOARDING_OFFICER;
import static com.elepay.identity.StaffRole.OPS;
import static com.elepay.identity.StaffRole.RISK_COMPLIANCE;
import static com.elepay.identity.StaffRole.SUPPORT_AGENT;
import static com.elepay.identity.StaffRole.SUPPORT_SUPERVISOR;
import static com.elepay.identity.StaffRole.TECHNICAL_OPS;

import java.util.EnumSet;
import java.util.Set;

/**
 * What each staff role may do in the operations console. This is the only place that says so: every ops control asks
 * for a duty, the server tells the console which duties the caller has, and the Staff screen lists them.
 *
 * <p>{@code ops_admin} has every duty. {@code ops} is the older do-everything role; it keeps what it had before
 * departments existed and gains nothing new.
 */
public enum Duty {
    SUPPORT("Find customers, log complaints, ask for a phone change or PIN reset",
            SUPPORT_AGENT, SUPPORT_SUPERVISOR, RISK_COMPLIANCE, OPS),
    APPROVE_SUPPORT("Approve phone changes and PIN resets asked for by someone else", SUPPORT_SUPERVISOR),
    COMPLAINTS("Work complaints and hardship cases to a decision", DISPUTES_OFFICER, SUPPORT_SUPERVISOR, RISK_COMPLIANCE, OPS),
    EDIT_HELP("Write and publish help centre answers", HELP_EDITOR, SUPPORT_SUPERVISOR),
    OPEN_DISPUTES("Open disputes", ONBOARDING_OFFICER, SUPPORT_AGENT, SUPPORT_SUPERVISOR, DISPUTES_OFFICER, RISK_COMPLIANCE, OPS),
    RESOLVE_DISPUTES("Decide disputes", DISPUTES_OFFICER, FINANCE_OPS, OPS),
    ONBOARD("Review new merchants, enrol customers, check settlement accounts", ONBOARDING_OFFICER, RISK_COMPLIANCE, OPS),
    FINANCE("Run settlements, reconciliation, suspense, revenue sweeps and trust account changes", FINANCE_OPS, OPS),
    RISK("Freeze payouts and accounts, work compliance cases, ask for KYC level changes", RISK_COMPLIANCE, OPS),
    CHANGE_ROUTES("Ask for payment route changes", TECHNICAL_OPS),
    RUN_PLATFORM("Manage platform cells and record device health", TECHNICAL_OPS, OPS),
    CHANGE_FINANCE_SETTINGS("Ask for changes to fees, payouts, treasury, credit, FX and payroll settings", FINANCE_OPS),
    CHANGE_RISK_SETTINGS("Ask for changes to risk, AML, KYC, wallet and agent settings", RISK_COMPLIANCE),
    VIEW_MERCHANTS("See merchants, their keys and terminals, and disputes", SUPPORT_AGENT, SUPPORT_SUPERVISOR,
            DISPUTES_OFFICER, ONBOARDING_OFFICER, TECHNICAL_OPS, FINANCE_OPS, RISK_COMPLIANCE, AUDITOR, OPS),
    VIEW_MERCHANT_MONEY("See a merchant's balances and statements", SUPPORT_AGENT, SUPPORT_SUPERVISOR, DISPUTES_OFFICER,
            ONBOARDING_OFFICER, FINANCE_OPS, RISK_COMPLIANCE, AUDITOR, OPS),
    VIEW_FINANCE("See company accounts, trust money, sweeps, reconciliation and FX", FINANCE_OPS, AUDITOR, OPS),
    VIEW_RISK("See compliance cases, legal holds and the audit log", RISK_COMPLIANCE, AUDITOR, OPS),
    VIEW_BUSINESS("See sales totals, business settings and all approval requests", FINANCE_OPS, RISK_COMPLIANCE, AUDITOR, OPS),
    VIEW_TECHNICAL("See routes, stuck payments, ledger checks and metrics", TECHNICAL_OPS, FINANCE_OPS, RISK_COMPLIANCE,
            AUDITOR, OPS),
    ADMINISTER("Approve other departments' requests, manage staff roles and all remaining settings");

    private final String label;
    private final Set<StaffRole> roles;

    Duty(String label, StaffRole... roles) {
        this.label = label;
        this.roles = roles.length == 0 ? EnumSet.noneOf(StaffRole.class) : EnumSet.copyOf(Set.of(roles));
    }

    public String label() { return label; }

    public boolean heldBy(StaffRole role) {
        return role == StaffRole.OPS_ADMIN || role == StaffRole.MAIN_ADMIN || roles.contains(role);
    }
}
