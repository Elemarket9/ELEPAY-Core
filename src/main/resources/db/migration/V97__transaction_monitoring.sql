-- Bug-hunt I1/I2: transaction monitoring is wired into money flows.

-- Case numbers come from a sequence (the old millisecond suffix repeated every 1,000 s and collided with
-- the UNIQUE constraint, silently losing cases).
CREATE SEQUENCE IF NOT EXISTS compliance_case_seq START 100000;

-- Who the case is about: a wallet customer or a merchant (both are ELEPAY customers for AML purposes).
ALTER TABLE compliance_case ADD COLUMN IF NOT EXISTS subject_type varchar(16) NOT NULL DEFAULT 'customer'
    CHECK (subject_type IN ('customer', 'merchant', 'enterprise'));
CREATE INDEX IF NOT EXISTS comp_case_subject_rule_idx
    ON compliance_case (customer_id, triggered_rule, created_at DESC);

-- Monitored money movements, one row per source event (idempotent on source_ref), used as the history the
-- AML and structuring rules evaluate against.
CREATE TABLE IF NOT EXISTS aml_monitoring_event (
    id              uuid PRIMARY KEY,
    subject_type    varchar(16) NOT NULL CHECK (subject_type IN ('customer', 'merchant', 'enterprise')),
    subject_id      uuid        NOT NULL,
    direction       varchar(8)  NOT NULL CHECK (direction IN ('INFLOW', 'OUTFLOW')),
    amount_pesewas  bigint      NOT NULL CHECK (amount_pesewas > 0),
    currency        char(3)     NOT NULL DEFAULT 'GHS',
    source          varchar(32) NOT NULL,
    source_ref      text        NOT NULL UNIQUE,
    occurred_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS aml_event_subject_time_idx
    ON aml_monitoring_event (subject_type, subject_id, occurred_at DESC);
