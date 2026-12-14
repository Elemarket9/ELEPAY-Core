-- V104: Payment custody is switched in the ops console, not in env.
--
-- 1. platform_custody_switch (owned by com.elepay.common / PaymentCustody): one row. ON by default, so a
--    deployment that allows custody runs custodial from launch. Any ops admin can switch it OFF at once;
--    only the main admin can switch it back ON. The env property remains only as an optional hard ceiling.
-- 2. main_admin: the single platform-owner account. Given to the longest-standing active ops admin if
--    nobody holds it; an ops admin can otherwise claim it once in the console while it is unassigned.
CREATE TABLE platform_custody_switch (
    id          SMALLINT     PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    enabled     BOOLEAN      NOT NULL DEFAULT true,
    reason      TEXT,
    updated_by  TEXT         NOT NULL DEFAULT 'system',
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
INSERT INTO platform_custody_switch (id, enabled, reason) VALUES (1, true, 'Custodial from launch');

UPDATE auth_account SET roles = roles || ',main_admin', updated_at = now()
WHERE id = (
    SELECT id FROM auth_account
    WHERE status = 'active' AND 'ops_admin' = ANY (regexp_split_to_array(trim(roles), '\s*,\s*'))
    ORDER BY created_at, id LIMIT 1)
AND NOT EXISTS (SELECT 1 FROM auth_account
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\s*,\s*')));
