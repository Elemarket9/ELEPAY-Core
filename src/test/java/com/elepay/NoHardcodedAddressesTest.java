package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The operator decides every address ELEPAY uses, so none may be written into what ships. */
class NoHardcodedAddressesTest {
    private static final List<Path> SHIPPED = List.of(Path.of("src/main/java"), Path.of("src/main/resources"),
            Path.of("web/src"), Path.of("apps"), Path.of("plugins"), Path.of("deploy/docker-compose.prod.yml"));
    private static final Set<String> TYPES = Set.of("java", "properties", "json", "yml", "ts", "tsx", "php");
    private static final Pattern ADDRESS = Pattern.compile("https?://[\\w-]+(\\.[\\w-]+)+"
            + "|\\b[\\w-]+(\\.[\\w-]+)*\\.(com|org|gh|africa)\\b(?!\\.[a-z])", Pattern.CASE_INSENSITIVE);
    /** Names that look like addresses but are never contacted, and links to a licence or to WordPress itself. */
    private static final List<String> IDENTIFIERS = List.of("http://apache.org/xml/features/",
            "http://xml.org/sax/features/", "https://www.googleapis.com/auth/firebase.messaging",
            "http://www.w3.org/", "urn:iso:std", "https://www.apache.org/licenses/", "https://wordpress.org/plugins/woocommerce/");
    /** Local development only: never used by production builds of the web app and phone apps. */
    private static final Pattern LOCAL = Pattern.compile("https?://(127\\.0\\.0\\.1|10\\.0\\.2\\.2)\\b");

    @Test
    void nothingThatShipsContainsAnAddress() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path root : SHIPPED) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(NoHardcodedAddressesTest::isShippedSource).toList()) {
                    int number = 0;
                    for (String line : Files.readAllLines(file)) {
                        number++;
                        String code = line.strip();
                        if (code.startsWith("import ") || code.startsWith("package ")) continue;
                        for (String identifier : IDENTIFIERS) code = code.replace(identifier, "");
                        code = LOCAL.matcher(code).replaceAll("");
                        if (ADDRESS.matcher(code).find()) found.add(file + ":" + number + "  " + code);
                    }
                }
            }
        }
        assertThat(found).as("Make each of these a setting instead").isEmpty();
    }

    private static boolean isShippedSource(Path file) {
        String path = file.toString().replace('\\', '/');
        String name = file.getFileName().toString();
        return Files.isRegularFile(file) && TYPES.contains(name.substring(name.lastIndexOf('.') + 1))
                && !path.contains("/node_modules/") && !path.contains("/__tests__/") && !path.contains(".test.")
                && !path.contains("/dist/") && !path.contains("/.expo/") && !name.equals("package-lock.json");
    }
}
