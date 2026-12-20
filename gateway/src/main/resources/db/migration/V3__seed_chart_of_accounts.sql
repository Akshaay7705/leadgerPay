INSERT INTO accounts (code, type)
VALUES
    ('stripe_clearing', 'asset'),
    ('revenue', 'revenue')
ON CONFLICT (code) DO NOTHING;
