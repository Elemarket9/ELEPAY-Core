-- Signed tap tags (NXP NTAG 424 DNA). The tag adds its serial number, a tap counter and a signature to its address on
-- every tap, so a copied address or a replayed tap is refused. Plain tags keep working as before.
ALTER TABLE pos_tap_point
    ADD COLUMN signing_key   text,        -- envelope-encrypted AES-128 key; null for a plain tag
    ADD COLUMN tag_uid       varchar(14), -- serial number of the first tag that tapped with this key
    ADD COLUMN last_counter  int;         -- highest tap counter accepted

-- One accepted signed tap. A tap can be used once, so a phone that tapped before the bill was ready waits on this pass.
CREATE TABLE pos_tap_pass (
    id              uuid PRIMARY KEY,
    tap_point_id    uuid NOT NULL REFERENCES pos_tap_point(id),
    tap_session_id  uuid REFERENCES pos_tap_session(id), -- the bill this tap opened; it never opens another
    expires_at      timestamptz NOT NULL
);
CREATE INDEX idx_pos_tap_pass_point ON pos_tap_pass(tap_point_id);
