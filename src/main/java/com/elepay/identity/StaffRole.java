package com.elepay.identity;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** The staff roles of the operations console: the seven support sections, then audit and management. {@link Duty} says what each may do. */
public enum StaffRole {
    ONBOARDING_OFFICER("Merchant Support and Partner Success", "Merchant Support Officer"),
    SUPPORT_AGENT("Customer Service and Payer Support", "Customer Service Agent"),
    SUPPORT_SUPERVISOR("Customer Service and Payer Support", "Customer Service Supervisor"),
    TECHNICAL_OPS("Technical Support and Integration", "Technical Support Engineer"),
    FINANCE_OPS("Payments, Settlement and Finance", "Finance Officer"),
    RISK_COMPLIANCE("Risk, Fraud and Compliance", "Risk and Compliance Officer"),
    DISPUTES_OFFICER("Complaints, Hardship and Disputes", "Complaints and Disputes Officer"),
    HELP_EDITOR("Self-Service", "Help Centre Editor"),
    /** Can look at everything its duties allow and change nothing: {@link SecurityConfig} refuses every write. */
    AUDITOR("Internal Audit", "Auditor (view only)"),
    OPS_ADMIN("Management", "Operations Administrator"),
    /** Always held together with ops_admin. Moved only by the holder. */
    MAIN_ADMIN("Management", "Main Administrator"),
    /** Kept for accounts that already have it. It mixes every department, so it can no longer be given out. */
    OPS("Older role", "General Operations");

    private final String department;
    private final String title;

    StaffRole(String department, String title) {
        this.department = department;
        this.title = title;
    }

    public String code() { return name().toLowerCase(java.util.Locale.ROOT); }
    public String department() { return department; }
    public String title() { return title; }

    public static Optional<StaffRole> of(String code) {
        return Arrays.stream(values()).filter(r -> r.code().equals(code)).findFirst();
    }

    public static Set<String> codes() {
        return Arrays.stream(values()).map(StaffRole::code).collect(Collectors.toUnmodifiableSet());
    }
}
