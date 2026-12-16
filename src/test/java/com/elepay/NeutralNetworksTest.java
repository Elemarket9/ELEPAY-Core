package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.identity.KillSwitchService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** ELEPAY belongs to no mobile money network: none is named in what ships, and all are treated alike. */
class NeutralNetworksTest {
    private static final List<Path> SHIPPED = List.of(Path.of("src/main/java"), Path.of("src/main/resources"),
            Path.of("web/src"), Path.of("apps"), Path.of("plugins"), Path.of("deploy"));
    private static final Set<String> TYPES = Set.of("java", "properties", "yml", "yaml", "conf", "ts", "tsx", "php", "txt");
    private static final Pattern BRAND = Pattern.compile("(?i:\\bmtn|telecel|airtel|vodafone)|MTN|MoMo\\b|\\*\\d{3}#");

    @ParameterizedTest
    @ValueSource(strings = {"mtn", "telecel", "a-network-connected-next-year"})
    void theMobileMoneySwitchesCoverEveryNetwork(String network) {
        assertThat(KillSwitchService.railSwitch("charge", network)).isEqualTo(KillSwitchService.MOBILE_MONEY_COLLECTIONS);
        assertThat(KillSwitchService.railSwitch("payout", network)).isEqualTo(KillSwitchService.MOBILE_MONEY_PAYOUTS);
        assertThat(KillSwitchService.railSwitch("refund", network)).as("refunds are never blocked").isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"bank", "custodian", "ghqr"})
    void otherConnectionsAreNotMobileMoney(String rail) {
        assertThat(KillSwitchService.railSwitch("charge", rail)).isNull();
        assertThat(KillSwitchService.railSwitch("payout", rail)).isNull();
    }

    @Test
    void nothingThatShipsNamesANetwork() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path root : SHIPPED) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(NeutralNetworksTest::isShippedSource).toList()) {
                    int number = 0;
                    for (String line : Files.readAllLines(file)) {
                        number++;
                        // Stored switch IDs, never shown to anyone.
                        String text = line.replace("\"mtn-collections\"", "").replace("\"mtn-payouts\"", "");
                        if (BRAND.matcher(text).find()) found.add(file + ":" + number + "  " + line.strip());
                    }
                }
            }
        }
        assertThat(found).as("Say \"mobile money\", and take the network from configuration").isEmpty();
    }

    private static boolean isShippedSource(Path file) {
        String path = file.toString().replace('\\', '/');
        String name = file.getFileName().toString();
        return Files.isRegularFile(file) && TYPES.contains(name.substring(name.lastIndexOf('.') + 1))
                && !path.contains("/node_modules/") && !path.contains("/__tests__/") && !path.contains(".test.")
                && !path.contains("/dist/") && !path.contains("/.expo/");
    }
}
