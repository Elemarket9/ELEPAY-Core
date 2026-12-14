-- V94: Non-custodial launch mode.
--
-- 1. merchant_custody_mode (owned by com.elepay.common / PaymentCustody): per-merchant pin under the
--    deployment-wide elepay.payments.custody-mode ceiling. No row = follow the deployment mode.
-- 2. pos_eod_reconciliation (+ lines) (owned by com.elepay.merchanttools): the restaurant's end-of-day
--    check of ELEPAY-recorded takings against its counted cash, own MoMo statement, card machine batch
--    report and bank statement. ELEPAY never holds these funds; this only evidences the recorded GMV.

CREATE TABLE merchant_custody_mode (
    merchant_id UUID PRIMARY KEY REFERENCES merchant (id),
    mode        VARCHAR(16)  NOT NULL CHECK (mode IN ('NON_CUSTODIAL', 'CUSTODIAL')),
    reason      VARCHAR(500) NOT NULL,
    updated_by  TEXT         NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE pos_eod_reconciliation (
    id                     UUID PRIMARY KEY,
    merchant_id            UUID        NOT NULL REFERENCES merchant (id),
    branch_id              UUID,
    business_date          DATE        NOT NULL,
    status                 VARCHAR(16) NOT NULL CHECK (status IN ('MATCHED', 'VARIANCE')),
    recorded_total_pesewas BIGINT      NOT NULL,
    declared_total_pesewas BIGINT      NOT NULL,
    variance_total_pesewas BIGINT      NOT NULL,
    tolerance_pesewas      BIGINT      NOT NULL DEFAULT 0 CHECK (tolerance_pesewas >= 0),
    revision               INT         NOT NULL DEFAULT 1 CHECK (revision >= 1),
    notes                  VARCHAR(1000),
    submitted_by           TEXT        NOT NULL,
    submitted_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One reconciliation per merchant, branch (or whole merchant) and Accra business day.
CREATE UNIQUE INDEX uq_pos_eod_reconciliation_scope_day
    ON pos_eod_reconciliation (merchant_id, COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid), business_date);

CREATE INDEX idx_pos_eod_reconciliation_merchant_date
    ON pos_eod_reconciliation (merchant_id, business_date);

CREATE TABLE pos_eod_reconciliation_line (
    reconciliation_id UUID        NOT NULL REFERENCES pos_eod_reconciliation (id) ON DELETE CASCADE,
    tender_type       VARCHAR(32) NOT NULL,
    recorded_pesewas  BIGINT      NOT NULL,
    recorded_count    INT         NOT NULL,
    referenced_count  INT         NOT NULL,
    declared_pesewas  BIGINT      NOT NULL CHECK (declared_pesewas >= 0),
    variance_pesewas  BIGINT      NOT NULL,
    PRIMARY KEY (reconciliation_id, tender_type)
);

-- Traction reporting scans tenders by merchant and time.
CREATE INDEX IF NOT EXISTS idx_pos_tender_payment_merchant_created
    ON pos_tender_payment (merchant_id, created_at)
    WHERE status = 'SUCCESS';
