-- Customers who cannot keep up with what they owe are handled as complaints of their own kind.
ALTER TABLE consumer_complaint DROP CONSTRAINT IF EXISTS consumer_complaint_complaint_type_check;
ALTER TABLE consumer_complaint ADD CONSTRAINT consumer_complaint_complaint_type_check CHECK (complaint_type IN (
    'FRAUD', 'DISPUTE', 'SERVICE_ERROR', 'SYSTEM_DOWNTIME', 'MISCONDUCT OTHER', 'HARDSHIP'));
CREATE INDEX consumer_complaint_queue ON consumer_complaint (status, created_at);

-- Self-service answers, written by staff in the ops console. Unpublished rather than deleted.
CREATE TABLE help_article (
    id          uuid PRIMARY KEY,
    audience    text NOT NULL CHECK (audience IN ('payer', 'merchant', 'developer')),
    question    text NOT NULL CHECK (length(question) BETWEEN 5 AND 200),
    answer      text NOT NULL CHECK (length(answer) BETWEEN 5 AND 4000),
    published   boolean NOT NULL DEFAULT false,
    updated_by  text NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- Starting drafts. None is public until a member of staff has checked it and published it.
INSERT INTO help_article (id, audience, question, answer, published, updated_by) VALUES
    (gen_random_uuid(), 'payer', 'I paid but the shop says it has not received the money', 'The payment may still be waiting for confirmation from your network. Do not pay again yet. Keep the payment page open, or ask the shop to check the order again in a few minutes. If it is still not confirmed, contact us with the payment reference.', false, 'system'),
    (gen_random_uuid(), 'payer', 'I did not get a prompt to approve my payment', 'Open your mobile money menu or app and look for pending approvals. Check that the phone number you entered is correct and that your phone has network coverage.', false, 'system'),
    (gen_random_uuid(), 'payer', 'Someone asked me for my PIN', 'Never share your PIN or a code with anyone, including people who say they work for us. We will never ask for them. If you have already shared one, contact us straight away.', false, 'system'),
    (gen_random_uuid(), 'payer', 'I am finding it hard to repay what I owe', 'Contact us as early as you can and tell us you are in difficulty. We will record it as a hardship case and a member of our team will talk through it with you.', false, 'system'),
    (gen_random_uuid(), 'merchant', 'Why is my account still under review?', 'A member of our team checks every new business before it can take payments. We will contact you if we need anything else.', false, 'system'),
    (gen_random_uuid(), 'merchant', 'A customer disputes a payment. What happens?', 'The disputed amount is held while we look into it. You can send us proof of delivery or service. We then decide and tell both sides.', false, 'system'),
    (gen_random_uuid(), 'developer', 'How do I know a payment succeeded?', 'Use the signed webhook, or read the payment status from the API with your secret key. Do not rely on the customer returning to your page.', false, 'system');
