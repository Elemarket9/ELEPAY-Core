package com.elepay.common;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Where a service reads its business settings: live from the console ({@link PlatformSettings}) in the running
 * platform, or fixed values in tests and tools. Code never reads these settings from the environment.
 */
@FunctionalInterface
public interface SettingValues {

    String get(SettingDefinition definition);

    default long getLong(SettingDefinition definition) {
        return Long.parseLong(get(definition));
    }

    default int getInt(SettingDefinition definition) {
        return Math.toIntExact(getLong(definition));
    }

    default double getDouble(SettingDefinition definition) {
        return Double.parseDouble(get(definition));
    }

    default boolean getFlag(SettingDefinition definition) {
        return Boolean.parseBoolean(get(definition));
    }

    default BigDecimal getDecimal(SettingDefinition definition) {
        return new BigDecimal(get(definition));
    }

    /** Every setting at its code default. */
    SettingValues DEFAULTS = SettingDefinition::defaultValue;

    /** The console store when present, otherwise the defaults (services built outside Spring). */
    static SettingValues orDefaults(PlatformSettings settings) {
        return settings == null ? DEFAULTS : settings;
    }

    /** Fixed values for some settings, defaults for the rest. Values are validated like a console change. */
    static SettingValues fixed(Map<SettingDefinition, ?> values) {
        Map<String, String> byKey = new java.util.HashMap<>();
        values.forEach((d, v) -> byKey.put(d.key(), d.validator().validate(String.valueOf(v), k -> null)));
        return d -> byKey.getOrDefault(d.key(), d.defaultValue());
    }
}
