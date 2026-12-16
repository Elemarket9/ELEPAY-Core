-- Audit checkpoints v2: one IETF-composite ML-DSA-65 + Ed25519 signature (draft-ietf-lamps-pq-composite-sigs),
-- stored self-describing (format, suite id, key id, signature) in `signature`. Version 1 rows keep their separate
-- Ed25519 and ML-DSA-65 signatures and still verify. Only DDL: the table's immutability triggers fire on
-- UPDATE/DELETE/TRUNCATE, and no existing row is rewritten (the new column's default is applied without an UPDATE).
ALTER TABLE audit_checkpoint ADD COLUMN signature_version smallint NOT NULL DEFAULT 1;
ALTER TABLE audit_checkpoint ADD COLUMN signature text;
ALTER TABLE audit_checkpoint ALTER COLUMN ed25519_signature DROP NOT NULL,
                             ALTER COLUMN mldsa65_signature DROP NOT NULL;
ALTER TABLE audit_checkpoint ADD CONSTRAINT audit_checkpoint_signature_by_version CHECK (
    (signature_version = 1 AND ed25519_signature IS NOT NULL AND mldsa65_signature IS NOT NULL AND signature IS NULL)
    OR (signature_version = 2 AND signature IS NOT NULL AND ed25519_signature IS NULL AND mldsa65_signature IS NULL));
