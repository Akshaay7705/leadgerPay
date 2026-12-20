-- Durable fake-provider charges so a gateway restart does not lose provider state that
-- reconciliation compares against the ledger. Used only when the fake provider is active.
CREATE TABLE fake_provider_charges (
    idempotency_key text PRIMARY KEY CHECK (idempotency_key <> ''),
    provider_charge_id text NOT NULL UNIQUE CHECK (provider_charge_id <> ''),
    topup_id uuid NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    succeeded boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX fake_provider_charges_created_at_idx ON fake_provider_charges (created_at);
