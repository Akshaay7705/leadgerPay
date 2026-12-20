CREATE TABLE reconciliation_reports (
    id uuid PRIMARY KEY,
    window_from timestamptz NOT NULL,
    window_to timestamptz NOT NULL,
    repair boolean NOT NULL,
    report jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX reconciliation_reports_created_at_idx ON reconciliation_reports (created_at);
