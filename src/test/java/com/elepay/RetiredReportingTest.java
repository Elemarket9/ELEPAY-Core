package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class RetiredReportingTest {
    @Test
    void retiredReporterStaysOutOfCoreAndClients() throws IOException {
        var matches = new ArrayList<Path>();
        for (String root : List.of("src/main", "src/test", "web/src", "apps", "docs", "deploy", "scripts",
                "README.md", "pom.xml", ".github/workflows")) {
            if (!Files.exists(Path.of(root))) continue;
            try (var paths = Files.walk(Path.of(root))) {
                for (var path : paths.filter(Files::isRegularFile).toList()) {
                    String name = path.getFileName().toString();
                    if (name.equals("RetiredReportingTest.java")
                            || path.equals(Path.of("src/main/resources/db/migration/V52__emtech_regulatory_reporting.sql"))
                            || path.toString().matches(".*[/\\\\](node_modules|dist|build|target)[/\\\\].*")
                            || !name.matches(".*\\.(java|properties|sql|ts|tsx|js|jsx|json|xml|md|yml|yaml|sh|html|env|example)")) {
                        continue;
                    }
                    if (path.toString().toLowerCase(Locale.ROOT).contains("emtech")
                            || Files.readString(path).toLowerCase(Locale.ROOT).contains("emtech")) {
                        matches.add(path);
                    }
                }
            }
        }
        assertThat(matches).as("Retired reporting references").isEmpty();
    }
}
