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
        String checked = validator.validate(defaultValue, k -> null);
        if (!checked.equals(defaultValue)) {
            throw new IllegalArgumentException("Default for " + key + " is not in normalised form: " + defaultValue);
        }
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

    /** Adds a cross-setting rule after the value's own validation. */
    public static Validator and(Validator first, Validator second) {
        return (value, current) -> second.validate(first.validate(value, current), current);
    }
}
