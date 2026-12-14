package com.elepay;

import com.elepay.common.PlatformSettings;
import com.elepay.common.SettingDefinition;

/** Changes console settings in integration tests through the same apply path an approved proposal uses. */
public final class TestSettings {
    private TestSettings() {}

    public static void set(PlatformSettings settings, SettingDefinition definition, Object value) {
        String v = String.valueOf(value);
        if (settings.validate(definition.key(), v).equals(settings.get(definition))) return;
        settings.apply(definition.key(), v, settings.version(definition.key()), "test", "test", null, "test");
    }

    public static void reset(PlatformSettings settings, SettingDefinition definition) {
        set(settings, definition, definition.defaultValue());
    }
}
