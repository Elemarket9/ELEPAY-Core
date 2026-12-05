package com.elepay.common;

import java.util.UUID;

/**
 * Published when a customer is enrolled or a merchant applies, so compliance can screen the new subject
 * (politically exposed persons) without the onboarding modules depending on compliance.
 *
 * @param subjectType {@code customer} or {@code merchant}
 * @param name        the name to screen (customer display name, merchant legal name)
 */
public record SubjectOnboarded(String subjectType, UUID subjectId, String name) {}
