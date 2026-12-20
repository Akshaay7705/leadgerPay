CREATE TABLE wallets (
    id uuid PRIMARY KEY,
    currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    account_id bigint NOT NULL UNIQUE REFERENCES accounts (id),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE invoices (
    id uuid PRIMARY KEY,
    resource_id text NOT NULL CHECK (resource_id <> ''),
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status text NOT NULL CHECK (status IN ('OPEN', 'PAID', 'CONSUMED')),
    expires_at timestamptz NOT NULL,
    paid_wallet_id uuid REFERENCES wallets (id),
    receipt_expires_at timestamptz,
    paid_at timestamptz,
    consumed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX invoices_status_expires_idx ON invoices (status, expires_at);

CREATE TABLE idempotency_keys (
    endpoint text NOT NULL CHECK (endpoint <> ''),
    idempotency_key text NOT NULL CHECK (idempotency_key <> ''),
    request_hash text NOT NULL,
    state text NOT NULL CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    owner_token uuid NOT NULL,
    locked_until timestamptz NOT NULL,
    response_status integer,
    response_body text,
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    PRIMARY KEY (endpoint, idempotency_key)
);
