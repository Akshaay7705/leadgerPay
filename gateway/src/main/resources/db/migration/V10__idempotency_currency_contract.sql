-- Contract step: every idempotency key must now carry a currency. Refuse to continue if the
-- backfill job has not finished, so the failure is explicit instead of a partial constraint.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM idempotency_keys WHERE currency IS NULL) THEN
        RAISE EXCEPTION 'idempotency_keys.currency still has NULL rows; run the backfill job before applying V10';
    END IF;
END;
$$;

ALTER TABLE idempotency_keys
    ALTER COLUMN currency SET NOT NULL;
