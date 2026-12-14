-- Checkout limits and customer fees move from checkout_config to the console-managed platform_setting store
-- (same keys). Rows still at their seeded version 1 equal the code defaults and need no copy; anything that was
-- changed carries over with its history. checkout_config stays in place, read by nothing, as a record.
INSERT INTO platform_setting (key, value, version, updated_by, updated_at)
SELECT config_key, config_value, 1, updated_by, updated_at
FROM checkout_config
WHERE version > 1
ON CONFLICT (key) DO NOTHING;

INSERT INTO platform_setting_history (id, key, version, old_value, new_value, changed_by, reason, changed_at)
SELECT gen_random_uuid(), config_key, 1, NULL, config_value, updated_by,
       'Carried over from checkout_config version ' || version, updated_at
FROM checkout_config
WHERE version > 1
ON CONFLICT (key, version) DO NOTHING;
