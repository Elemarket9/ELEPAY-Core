-- Bug-hunt M2: a period can be POSTED at most once per account (re-runs return the existing posting).
-- Live accrual has been disabled since V21, so no duplicate POSTED rows are expected.
CREATE UNIQUE INDEX IF NOT EXISTS uq_interest_accrual_posted_period
    ON interest_accrual_record (account_id, calculation_date)
    WHERE status = 'POSTED';
