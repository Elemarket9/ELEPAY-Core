-- Tax on orders taken at the table, in hundredths of a percent (1500 = 15%). The manager sets it; nothing is
-- charged until they do. The order keeps the rate it started with, so added and cancelled dishes are taxed alike.
ALTER TABLE pos_merchant_settings
    ADD COLUMN table_tax_bps integer NOT NULL DEFAULT 0 CHECK (table_tax_bps BETWEEN 0 AND 5000);
ALTER TABLE pos_order
    ADD COLUMN tax_bps integer CHECK (tax_bps BETWEEN 0 AND 5000);
