package com.elepay.identity;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import org.springframework.core.env.Environment;

/**
 * Finds the {@link NativeTokenKeys} of a Spring context by that context's {@link Environment}, so each context
 * (including the several a test run caches) mints with its own keys.
 */
public final class NativeTokenKeyRegistry {
    private static final Map<Environment, NativeTokenKeys> BY_ENVIRONMENT =
            Collections.synchronizedMap(new WeakHashMap<>());

    private NativeTokenKeyRegistry() {}

    public static void register(Environment env, NativeTokenKeys keys) {
        if (env != null && keys != null) {
            BY_ENVIRONMENT.put(env, keys);
        }
    }

    public static void unregister(Environment env, NativeTokenKeys keys) {
        if (env != null) {
            BY_ENVIRONMENT.remove(env, keys);
        }
    }

    public static Optional<NativeTokenKeys> forEnvironment(Environment env) {
        return env == null ? Optional.empty() : Optional.ofNullable(BY_ENVIRONMENT.get(env));
    }
}
