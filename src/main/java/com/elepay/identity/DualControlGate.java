package com.elepay.identity;

import java.util.Map;

/**
 * Lets identity put its own sensitive changes (privileged staff role grants, security key resets) into the
 * maker-checker queue without depending on the security module, which implements this and applies the change
 * once a different person approves it.
 */
public interface DualControlGate {
    String STAFF_ROLE_GRANT = "STAFF_ROLE_GRANT";
    String SECURITY_KEY_RESET = "SECURITY_KEY_RESET";

    /** False only in local test runs; production refuses to start with dual control off. */
    boolean enforced();

    /** Records a proposal by {@code actor} and stops the request with {@code 202 pending_approval}. */
    void hold(String actionType, String resourceType, String resourceId, Map<String, Object> payload, String reason,
              Actor actor);
}
