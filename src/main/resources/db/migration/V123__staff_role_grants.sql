-- V115: Every staff role grant and removal is recorded (owned by com.elepay.identity / StaffRoleGrants).
--
-- Who gave which role to whom and when, and who approved it. Maker-checker reads this to refuse an approval
-- by the person who granted (or approved the grant of) the maker's role, and any approval while either
-- person's role is still in its cooling period. Rows are never updated or deleted.
CREATE TABLE staff_role_grant (
    id                      UUID         PRIMARY KEY,
    account_id              UUID         NOT NULL REFERENCES auth_account (id),
    role                    TEXT         NOT NULL,
    action                  TEXT         NOT NULL CHECK (action IN ('GRANT', 'REVOKE')),
    -- direct: no dual control needed (role cannot make or check approvals, or dual control is off locally);
    -- dual_control: approved in the maker-checker queue; bootstrap: nobody else could approve yet;
    -- claim / transfer: the main_admin role.
    kind                    TEXT         NOT NULL CHECK (kind IN ('direct', 'dual_control', 'bootstrap', 'claim', 'transfer')),
    granted_by              TEXT         NOT NULL,
    granted_by_account_id   UUID,
    approved_by             TEXT,
    approved_by_account_id  UUID,
    proposal_id             UUID,
    effective_at            TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX staff_role_grant_account_role_idx ON staff_role_grant (account_id, role, effective_at DESC);

CREATE OR REPLACE FUNCTION staff_role_grant_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'staff_role_grant is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER staff_role_grant_no_update_delete
    BEFORE UPDATE OR DELETE ON staff_role_grant
    FOR EACH ROW EXECUTE FUNCTION staff_role_grant_append_only();

-- Privileged staff grants and resetting another administrator's security keys wait for a second person.
ALTER TABLE maker_checker_proposal DROP CONSTRAINT IF EXISTS maker_checker_proposal_action_type_check;
ALTER TABLE maker_checker_proposal ADD CONSTRAINT maker_checker_proposal_action_type_check
    CHECK (action_type IN (
        'LARGE_PAYOUT', 'ESCROW_RELEASE', 'FORCE_SETTLEMENT', 'DISPUTE_RESOLUTION', 'SETTLEMENT_RULE_CHANGE',
        'FEE_SCHEDULE_CHANGE', 'DESTINATION_OPS_VERIFY', 'KILL_SWITCH_CHANGE', 'VELOCITY_CEILING_CHANGE',
        'PHONE_CHANGE', 'CUSTODIAN_CONFIG', 'MODULE_ENABLE', 'MERCHANT_UNFREEZE', 'REVENUE_SWEEP',
        'OPERATING_ACCOUNT_REGISTER', 'KYC_TIER_CHANGE', 'PLATFORM_SETTING_CHANGE', 'PAYMENT_ROUTE_CHANGE',
        'FRAUD_MODEL_CHANGE', 'STAFF_ROLE_GRANT', 'SECURITY_KEY_RESET'
    ));
