package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class DormantModulesTest {
    @Test
    void unusedLedgerWritersAreDormant() {
        for (String c : DormantModules.CLASSES) {
            assertThat(DormantModules.isDormant(c)).as(c).isTrue();
            assertThat(DormantModules.isDormant(c + "$Inner")).as(c + "$Inner").isTrue();
        }
        assertThat(DormantModules.isDormant("com.elepay.rails.GhipssInstantPayRail")).isFalse();
        assertThat(DormantModules.isDormant("com.elepay.lending.LoanContractService")).isTrue();
    }

    /** A dormant class is absent in production, so live code must not depend on it. */
    @Test
    void noLiveCodeDependsOnADormantClass() throws Exception {
        Path src = Path.of("src/main/java");
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String fqcn = src.relativize(f).toString().replace('/', '.').replace(".java", "");
                if (DormantModules.isDormant(fqcn) || fqcn.equals(DormantModules.class.getName())) continue;
                String code = Files.readString(f);
                for (String c : DormantModules.CLASSES) {
                    String simple = c.substring(c.lastIndexOf('.') + 1);
                    assertThat(code.matches("(?s).*\\b" + simple + "\\b.*"))
                            .as(fqcn + " uses dormant " + simple).isFalse();
                }
            }
        }
    }
}
