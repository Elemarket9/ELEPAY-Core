package com.elepay.compliance;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Unique compliance case numbers: database sequence when available, random otherwise (unit tests). */
final class CaseNumbers {
    private CaseNumbers() {}

    static String next(JdbcClient db, String prefix) {
        if (db != null) {
            Long n = db.sql("SELECT nextval('compliance_case_seq')").query(Long.class).single();
            return prefix + "-" + n;
        }
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 13).replace("-", "").toUpperCase();
    }
}
