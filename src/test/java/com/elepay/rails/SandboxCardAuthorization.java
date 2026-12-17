package com.elepay.rails;

import com.elepay.common.ApiException;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

/** Browser fixture for local test-run only. Never collects card details or contacts a provider. */
@Hidden
@Profile("sandbox & !prod")
@ConditionalOnProperty(name = "elepay.rails.sandbox.enabled", havingValue = "true")
@RestController
@RequestMapping(SandboxCardAuthorization.PATH)
class SandboxCardAuthorization {
    static final String PATH = "/v1/public/sandbox-rail/authorize";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1");
    private final JdbcClient db;
    private final SimulatedRail simulator;
    private final RailTransactions rails;

    SandboxCardAuthorization(JdbcClient db, SimulatedRail simulator, RailTransactions rails) {
        this.db = db;
        this.simulator = simulator;
        this.rails = rails;
    }

    @GetMapping("/{reference}")
    ResponseEntity<String> page(@PathVariable String reference, HttpServletRequest request) {
        Authorization checkout = checkoutFor(reference, request);
        if (checkout.finished()) return returnToCheckout(checkout.checkoutReference());
        String nonce = UUID.randomUUID().toString();
        request.getSession().setAttribute(sessionKey(reference), nonce);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_HTML)
                .body("""
                        <!doctype html>
                        <html lang="en"><head><meta charset="utf-8">
                        <meta name="viewport" content="width=device-width, initial-scale=1">
                        <title>Simulated card authorization</title></head><body><main>
                        <h1>Simulated card authorization</h1>
                        <p>Local testing only. No card details are needed and no real money moves.</p>
                        <form method="post" action="%s">
                        <input type="hidden" name="nonce" value="%s">
                        <button name="decision" value="approve">Approve test payment</button>
                        <button name="decision" value="decline">Decline test payment</button>
                        </form></main></body></html>
                        """.formatted(HtmlUtils.htmlEscape(PATH + "/" + reference), nonce));
    }

    @PostMapping(path = "/{reference}", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<String> decide(@PathVariable String reference, @RequestParam String nonce,
                                  @RequestParam String decision, HttpServletRequest request) {
        Authorization checkout = checkoutFor(reference, request);
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(sessionKey(reference)) instanceof String expected)
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), nonce.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "sandbox_authorization_expired", "Reopen the test authorization page");
        }
        boolean success = switch (decision) {
            case "approve" -> true;
            case "decline" -> false;
            default -> throw ApiException.badRequest("sandbox_decision_invalid", "Choose approve or decline");
        };

        // Only the first pending-to-final transition wins. Post the outcome the simulated rail stored,
        // not the submitted button value, through Core's existing signed callback processing.
        if (checkout.finished()) return returnToCheckout(checkout.checkoutReference());
        simulator.settle(reference, success);
        var result = simulator.query("charge", reference, null);
        String status = switch (result.status()) {
            case SUCCEEDED -> "succeeded";
            case FAILED -> "failed";
            default -> throw ApiException.conflict("sandbox_charge_not_final", "The test charge is not available");
        };
        var callback = simulator.callback(reference, status, null);
        rails.handleCallback(simulator.name(), Map.of("x-sandbox-signature", callback.getKey()), callback.getValue());
        session.removeAttribute(sessionKey(reference));
        return returnToCheckout(checkout.checkoutReference());
    }

    private record Authorization(String checkoutReference, String railStatus) {
        boolean finished() { return !("pending".equals(railStatus) || "unknown".equals(railStatus)); }
    }

    private Authorization checkoutFor(String reference, HttpServletRequest request) {
        if (!LOOPBACK.contains(request.getRemoteAddr()) || !LOOPBACK.contains(request.getLocalAddr())
                || !LOOPBACK.contains(request.getServerName())) {
            throw ApiException.notFound("Test authorization not found");
        }
        return db.sql("""
                SELECT c.reference, r.status FROM rail_transaction r
                JOIN simulated_rail_txn s ON s.reference = r.reference AND s.direction = 'charge'
                JOIN payment_attempt p ON p.rail_tx = r.id AND p.method = 'card'
                JOIN checkout c ON c.id = p.checkout_id
                WHERE r.reference = :ref AND r.rail = :rail AND r.direction = 'charge' AND r.channel = 'card'
                """).param("ref", reference).param("rail", simulator.name())
                .query((row, i) -> new Authorization(row.getString(1), row.getString(2))).optional()
                .orElseThrow(() -> ApiException.notFound("Test authorization not found"));
    }

    private static ResponseEntity<String> returnToCheckout(String reference) {
        URI path = UriComponentsBuilder.fromPath("/pay").pathSegment(reference).build().encode().toUri();
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(path).cacheControl(CacheControl.noStore()).build();
    }

    private static String sessionKey(String reference) {
        return SandboxCardAuthorization.class.getName() + "." + reference;
    }
}
