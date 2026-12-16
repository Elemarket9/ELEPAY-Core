-- Deactivate only the bundled example records. Keep references and accounting history.
UPDATE rail_route_config SET enabled = false WHERE id IN (
    '00000000-0000-0000-0000-000000000001',
    '00000000-0000-0000-0000-000000000002',
    '00000000-0000-0000-0000-000000000003',
    '00000000-0000-0000-0000-000000000004');

UPDATE bill_product SET is_active = false WHERE id IN (
    'b0000002-0000-0000-0000-000000000001',
    'b0000002-0000-0000-0000-000000000002',
    'b0000002-0000-0000-0000-000000000003',
    'b0000002-0000-0000-0000-000000000004',
    'b0000002-0000-0000-0000-000000000005',
    'b0000002-0000-0000-0000-000000000006',
    'b0000002-0000-0000-0000-000000000007',
    'b0000002-0000-0000-0000-000000000008',
    'b0000002-0000-0000-0000-000000000009',
    'b0000002-0000-0000-0000-000000000010');

UPDATE bill_provider SET is_active = false WHERE id IN (
    'b0000001-0000-0000-0000-000000000001',
    'b0000001-0000-0000-0000-000000000002',
    'b0000001-0000-0000-0000-000000000003',
    'b0000001-0000-0000-0000-000000000004',
    'b0000001-0000-0000-0000-000000000005');

UPDATE institution_registry SET is_active = false WHERE id IN (
    'b0000003-0000-0000-0000-000000000001',
    'b0000003-0000-0000-0000-000000000002',
    'b0000003-0000-0000-0000-000000000003',
    'b0000003-0000-0000-0000-000000000004',
    'b0000003-0000-0000-0000-000000000005');

UPDATE student_fee_record SET is_active = false WHERE id IN (
    'b0000004-0000-0000-0000-000000000001',
    'b0000004-0000-0000-0000-000000000002',
    'b0000004-0000-0000-0000-000000000003');

-- Only replace the original unconfigured example. Never redirect an existing account.
UPDATE custodian_trust_account
SET bank_code = 'UNCONFIGURED', bank_account_number = 'UNCONFIGURED', outflow_frozen = true
WHERE id = '00000000-0000-0000-0000-000000000049'
  AND bank_code = 'GCB' AND bank_account_number = '10102030405060'
  AND last_reconciled_bank_balance_pesewas IS NULL AND updated_by = 'system';

-- Do not attribute demo card ranges to a real issuer.
UPDATE card_bin SET issuer_bank = 'Unverified issuer'
WHERE version = '2026.1' AND updated_at = created_at AND (bin, issuer_bank) IN (
    ('411111', 'GCB Bank PLC'),
    ('512345', 'GCB Bank PLC'),
    ('402234', 'Ecobank Ghana PLC'),
    ('539983', 'Ecobank Ghana PLC'),
    ('428421', 'Stanbic Bank Ghana'),
    ('524128', 'Stanbic Bank Ghana'),
    ('456789', 'Absa Bank Ghana PLC'),
    ('541234', 'Absa Bank Ghana PLC'),
    ('489012', 'Zenith Bank Ghana'),
    ('434567', 'Fidelity Bank Ghana'),
    ('476543', 'Standard Chartered Bank Ghana'),
    ('900101', 'GhIPSS Gh-Link'),
    ('400000', 'Chase Bank USA'),
    ('555555', 'Barclays Bank UK'));

-- Empty until a deployment supplies verified fee schedules.
CREATE TABLE IF NOT EXISTS partner_fee_schedule (
    rail varchar(64) NOT NULL,
    version integer NOT NULL CHECK (version > 0),
    fee_bps integer NOT NULL CHECK (fee_bps BETWEEN 0 AND 10000),
    fixed_fee_pesewas bigint NOT NULL CHECK (fixed_fee_pesewas >= 0),
    cap_pesewas bigint CHECK (cap_pesewas >= 0),
    PRIMARY KEY (rail, version)
);
