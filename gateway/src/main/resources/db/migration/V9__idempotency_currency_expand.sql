-- Expand / contract step 1 (expand): add the new column as nullable so existing rows stay valid
-- while old application versions are still running. The application writes the currency on every
-- new idempotency key; historical rows are filled by the backfill job before the contract migration.
ALTER TABLE idempotency_keys
    ADD COLUMN currency char(3);

ALTER TABLE idempotency_keys
    ADD CONSTRAINT idempotency_keys_currency_format
    CHECK (currency IS NULL OR currency ~ '^[A-Z]{3}$');
