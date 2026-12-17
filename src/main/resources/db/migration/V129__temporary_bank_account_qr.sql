ALTER TABLE temporary_bank_account_attempt ADD COLUMN bank_qr_payload varchar(512);
ALTER TABLE temporary_bank_account_attempt ADD CONSTRAINT temporary_bank_qr_requires_assignment
    CHECK (bank_qr_payload IS NULL OR assignment_id IS NOT NULL);
CREATE UNIQUE INDEX temporary_bank_qr_unique ON temporary_bank_account_attempt (bank_qr_payload)
    WHERE bank_qr_payload IS NOT NULL;
