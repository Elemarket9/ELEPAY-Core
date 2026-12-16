-- V114: Wrong gift card PINs are counted and lock the card for a while, and short codes are stored as keyed hashes.

-- Consecutive wrong PINs since the last right one or the last lock. Five lock the card for 15 minutes.
ALTER TABLE crm_gift_card
    ADD COLUMN IF NOT EXISTS pin_failed_attempts integer NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS pin_locked_until timestamptz;

-- Keyed code hashes ("h2:<key id>:<HMAC-SHA-512>") are longer than the 64 hex characters of a plain SHA-256.
ALTER TABLE restaurant_kitchen_pairing ALTER COLUMN code_hash TYPE text;
