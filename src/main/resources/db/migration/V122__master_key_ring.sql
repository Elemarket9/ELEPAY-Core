-- Master key ring (docs/security-keys.md, "Master key ring and rotation").
-- Every root key of elepay.vault.master-key / elepay.vault.previous-master-keys is recorded in
-- key_rotation_metadata by its key id. check_value is an HMAC under a key-check subkey derived with HKDF from
-- that root key: it identifies the key material without revealing it, so a key id that is later configured with
-- different material is refused in production instead of silently making its data unreadable.
-- No key material is stored.
ALTER TABLE key_rotation_metadata ADD COLUMN IF NOT EXISTS check_value varchar(64);
