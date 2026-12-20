CREATE TABLE processed_events (
    event_id uuid PRIMARY KEY,
    aggregate_id text NOT NULL CHECK (aggregate_id <> ''),
    event_sequence bigint NOT NULL CHECK (event_sequence > 0),
    type text NOT NULL CHECK (type <> ''),
    processed_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE aggregate_state (
    aggregate_id text PRIMARY KEY,
    last_sequence bigint NOT NULL CHECK (last_sequence > 0),
    last_event_id uuid NOT NULL,
    last_type text NOT NULL CHECK (last_type <> ''),
    payload jsonb NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
