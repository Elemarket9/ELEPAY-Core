CREATE TABLE checkout_return_domain (
    merchant_id uuid PRIMARY KEY REFERENCES merchant(id) ON DELETE CASCADE,
    binding_id uuid NOT NULL,
    host varchar(253) NOT NULL,
    path_template varchar(400) NOT NULL,
    proof varchar(64) NOT NULL,
    verified_at timestamptz
);

ALTER TABLE checkout ADD COLUMN return_binding_id uuid;
ALTER TABLE checkout ADD COLUMN return_path varchar(512);
ALTER TABLE checkout ADD CONSTRAINT checkout_return_binding_pair
    CHECK ((return_binding_id IS NULL) = (return_path IS NULL));
