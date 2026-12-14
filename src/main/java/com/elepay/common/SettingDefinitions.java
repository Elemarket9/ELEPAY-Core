package com.elepay.common;

import java.util.List;

/** Implemented by each module that owns business settings; {@link PlatformSettings} collects every bean. */
public interface SettingDefinitions {
    List<SettingDefinition> settings();
}
