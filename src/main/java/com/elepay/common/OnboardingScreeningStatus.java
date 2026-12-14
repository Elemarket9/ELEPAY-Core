package com.elepay.common;

import java.util.UUID;

/**
 * Module-boundary SPI so onboarding modules (e.g. merchant) can ask whether a subject's onboarding screening
 * is unresolved without touching compliance tables or creating a Spring Modulith cycle.
 */
public interface OnboardingScreeningStatus {
    /** True when the subject has an open or rejected PEP case, or an open screening failure. */
    boolean blocksActivation(String subjectType, UUID subjectId);
}
