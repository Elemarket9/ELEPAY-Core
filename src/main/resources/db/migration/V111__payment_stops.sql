-- A stopped payment is rolled back, and its risk record used to disappear with it. The record is now written again after
-- the rollback, with the reason in plain words for support. extra_check says how an extra check was met.
ALTER TABLE risk_evaluations
    ADD COLUMN stopped boolean NOT NULL DEFAULT false,
    ADD COLUMN reason text,
    ADD COLUMN extra_check text;
