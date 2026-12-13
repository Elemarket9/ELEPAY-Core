-- Customer KYC tier changes go through maker-checker: a risk and compliance officer proposes the new tier with
-- the evidence relied on, and a different operations administrator approves it. Until now no code path could
-- raise a wallet above Tier 1.
ALTER TABLE maker_checker_proposal DROP CONSTRAINT IF EXISTS maker_checker_proposal_action_type_check;
ALTER TABLE maker_checker_proposal ADD CONSTRAINT maker_checker_proposal_action_type_check
    CHECK (action_type IN (
        'LARGE_PAYOUT',
        'ESCROW_RELEASE',
        'FORCE_SETTLEMENT',
        'DISPUTE_RESOLUTION',
        'SETTLEMENT_RULE_CHANGE',
        'FEE_SCHEDULE_CHANGE',
        'DESTINATION_OPS_VERIFY',
        'KILL_SWITCH_CHANGE',
        'VELOCITY_CEILING_CHANGE',
        'PHONE_CHANGE',
        'CUSTODIAN_CONFIG',
        'MODULE_ENABLE',
        'MERCHANT_UNFREEZE',
        'REVENUE_SWEEP',
        'OPERATING_ACCOUNT_REGISTER',
        'KYC_TIER_CHANGE'
    ));
