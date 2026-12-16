-- A fraud model that learns from this platform's own payments. It reads what was recorded after the fact and raises
-- alerts; no payment waits for it. Predictions made by the old hand-written formula are kept as history.
ALTER TABLE risk_evaluations ADD COLUMN target text;
CREATE INDEX risk_evaluations_target ON risk_evaluations (target, created_at);
CREATE INDEX risk_evaluations_created ON risk_evaluations (created_at);

-- What a person decided about a payment. This is what the model learns from.
CREATE TABLE fraud_label (
    evaluation_id uuid PRIMARY KEY REFERENCES risk_evaluations (id),
    fraud         boolean NOT NULL,
    note          text,
    labelled_by   text NOT NULL,
    labelled_at   timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE fraud_model (
    id           uuid PRIMARY KEY,
    version      integer GENERATED ALWAYS AS IDENTITY UNIQUE,
    status       text NOT NULL CHECK (status IN ('candidate', 'not_good_enough', 'active', 'retired')),
    trained_by   text NOT NULL,
    trained_at   timestamptz NOT NULL DEFAULT now(),
    results      jsonb NOT NULL,
    trees        jsonb NOT NULL,
    threshold    double precision NOT NULL,
    activated_by text,
    activated_at timestamptz
);
CREATE UNIQUE INDEX fraud_model_one_active ON fraud_model (status) WHERE status = 'active';

ALTER TABLE risk_model_predictions ADD COLUMN evaluation_id uuid REFERENCES risk_evaluations (id);
CREATE UNIQUE INDEX risk_model_predictions_evaluation ON risk_model_predictions (evaluation_id);

ALTER TABLE maker_checker_proposal DROP CONSTRAINT IF EXISTS maker_checker_proposal_action_type_check;
ALTER TABLE maker_checker_proposal ADD CONSTRAINT maker_checker_proposal_action_type_check
    CHECK (action_type IN (
        'LARGE_PAYOUT', 'ESCROW_RELEASE', 'FORCE_SETTLEMENT', 'DISPUTE_RESOLUTION', 'SETTLEMENT_RULE_CHANGE',
        'FEE_SCHEDULE_CHANGE', 'DESTINATION_OPS_VERIFY', 'KILL_SWITCH_CHANGE', 'VELOCITY_CEILING_CHANGE',
        'PHONE_CHANGE', 'CUSTODIAN_CONFIG', 'MODULE_ENABLE', 'MERCHANT_UNFREEZE', 'REVENUE_SWEEP',
        'OPERATING_ACCOUNT_REGISTER', 'KYC_TIER_CHANGE', 'PLATFORM_SETTING_CHANGE', 'PAYMENT_ROUTE_CHANGE',
        'FRAUD_MODEL_CHANGE'
    ));
