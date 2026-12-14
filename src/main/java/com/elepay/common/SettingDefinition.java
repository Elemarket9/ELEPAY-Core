package com.elepay.common;

import java.math.BigDecimal;
import java.util.function.Function;

/**
 * A business setting that operations administrators change in the console (never in the environment).
 * The code holds the default; a value saved through maker-checker overrides it.
 *
 * @param key          stable identifier, e.g. {@code payroll.gh.paye_bands}
 * @param area         console grouping, e.g. "Payroll (Ghana)"
 * @param label        short human name
 * @param description  what the value controls and its format
 * @param unit         how the console should show it: pesewas, bps, percent, count, ratio, factor, text
 * @param defaultValue value used until an approved change exists
 * @param validator    checks a proposed value (it may read other settings' current values) and returns it normalised
 */
public record SettingDefinition(String key, String area, String label, String description, String unit,
                                String defaultValue, Validator validator) {

    /** Validates a proposed value. Throw {@link IllegalArgumentException} with a message an operator can act on. */
    @FunctionalInterface
    public interface Validator {
        String validate(String value, Function<String, String> currentValueOf);
    }

    public SettingDefinition {
        if (key == null || !key.matches("[a-z0-9_.]{3,120}")) throw new IllegalArgumentException("Bad setting key " + key);
        // The default must itself be valid; store it in the same normalised form a saved value would take.
        defaultValue = validator.validate(defaultValue, k -> null);
    }

    /** An amount in pesewas between {@code min} and {@code max}. */
    public static SettingDefinition amount(String key, String area, String label, String description, long dflt,
                                           long min, long max) {
        return new SettingDefinition(key, area, label, description, "pesewas", Long.toString(dflt), longBetween(min, max));
    }

    /** A rate in basis points (100 = 1%). */
    public static SettingDefinition bps(String key, String area, String label, String description, long dflt, long max) {
        return new SettingDefinition(key, area, label, description, "bps", Long.toString(dflt), longBetween(0, max));
    }

    /** A whole number such as a count, days or minutes; {@code unit} is what the console shows next to it. */
    public static SettingDefinition whole(String key, String area, String label, String description, String unit,
                                          long dflt, long min, long max) {
        return new SettingDefinition(key, area, label, description, unit, Long.toString(dflt), longBetween(min, max));
    }

    /** A fraction between {@code min} and {@code max}, shown as a ratio (0.8 = 80%). */
    public static SettingDefinition ratio(String key, String area, String label, String description, String dflt,
                                          String min, String max) {
        return new SettingDefinition(key, area, label, description, "ratio", dflt, decimalBetween(min, max));
    }

    /** A decimal score or multiplier between {@code min} and {@code max}. */
    public static SettingDefinition decimal(String key, String area, String label, String description, String unit,
                                            String dflt, String min, String max) {
        return new SettingDefinition(key, area, label, description, unit, dflt, decimalBetween(min, max));
    }

    /** On or off. */
    public static SettingDefinition flag(String key, String area, String label, String description, boolean dflt) {
        return new SettingDefinition(key, area, label, description, "flag", Boolean.toString(dflt), (value, current) -> {
            String v = value.trim().toLowerCase(java.util.Locale.ROOT);
            if (!v.equals("true") && !v.equals("false")) throw new IllegalArgumentException("Enter true or false");
            return v;
        });
    }

    /** Free text of 1 to {@code maxLength} characters, for wording such as receipt footers. */
    public static SettingDefinition text(String key, String area, String label, String description, String dflt,
                                         int maxLength) {
        return new SettingDefinition(key, area, label, description, "text", dflt, (value, current) -> {
            String v = value.strip();
            if (v.isEmpty() || v.length() > maxLength) {
                throw new IllegalArgumentException("Enter 1 to " + maxLength + " characters");
            }
            return v;
        });
    }

    public static Validator longBetween(long min, long max) {
        return (value, current) -> {
            long v;
            try {
                v = Long.parseLong(value.trim().replace("_", ""));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Enter a whole number");
            }
            if (v < min || v > max) throw new IllegalArgumentException("Must be between " + min + " and " + max);
            return Long.toString(v);
        };
    }

    public static Validator decimalBetween(String min, String max) {
        BigDecimal lo = new BigDecimal(min);
        BigDecimal hi = new BigDecimal(max);
        return (value, current) -> {
            BigDecimal v;
            try {
                v = new BigDecimal(value.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Enter a number");
            }
            if (v.compareTo(lo) < 0 || v.compareTo(hi) > 0) {
                throw new IllegalArgumentException("Must be between " + min + " and " + max);
            }
            return v.stripTrailingZeros().scale() <= 0 ? v.setScale(1).toPlainString() : v.stripTrailingZeros().toPlainString();
        };
    }

    /** Parses with {@code parser} (which throws on bad input) and keeps the trimmed text. */
    public static Validator parsedBy(Function<String, ?> parser) {
        return (value, current) -> {
            String v = value.trim();
            try {
                parser.apply(v);
            } catch (IllegalStateException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            return v;
        };
    }

    /** The value must be strictly above another setting's current value (e.g. a critical level above a high one). */
    public static Validator above(String otherKey, String otherName) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) <= 0) {
                throw new IllegalArgumentException("Must be above " + other + " (" + otherName + ")");
            }
            return value;
        };
    }

    /** The value must be strictly below another setting's current value. */
    public static Validator below(String otherKey, String otherName) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) >= 0) {
                throw new IllegalArgumentException("Must be below " + other + " (" + otherName + ")");
            }
            return value;
        };
    }

    /** The value must not exceed another setting's current value. */
    public static Validator notAbove(String otherKey, String otherName) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) > 0) {
                throw new IllegalArgumentException("Must not be above " + other + " (" + otherName + ")");
            }
            return value;
        };
    }

    /** The value must not fall below another setting's current value. */
    public static Validator notBelow(String otherKey, String otherName) {
        return (value, current) -> {
            String other = current.apply(otherKey);
            if (other != null && new BigDecimal(value).compareTo(new BigDecimal(other)) < 0) {
                throw new IllegalArgumentException("Must not be below " + other + " (" + otherName + ")");
            }
            return value;
        };
    }

    /** Adds a cross-setting rule after the value's own validation. */
    public static Validator and(Validator first, Validator second) {
        return (value, current) -> second.validate(first.validate(value, current), current);
    }
}
