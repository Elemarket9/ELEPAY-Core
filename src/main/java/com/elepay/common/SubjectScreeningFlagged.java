package com.elepay.common;

import java.util.UUID;

/**
 * Published by compliance when onboarding screening of a subject matches a PEP or could not complete,
 * so the owning module can restrict the subject without depending on compliance.
 *
 * @param subjectType {@code customer} or {@code merchant}
 * @param reason      {@code pep_match} or {@code pep_screening_failed}
 */
public record SubjectScreeningFlagged(String subjectType, UUID subjectId, String reason) {}
