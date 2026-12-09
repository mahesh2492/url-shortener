CREATE SEQUENCE IF NOT EXISTS url_id_seq START WITH 100000000 INCREMENT BY 1;

CREATE TABLE IF NOT EXISTS urls (
    id BIGINT PRIMARY KEY,
    short_code VARCHAR(11) UNIQUE NOT NULL,
    long_url TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Seed the hot benchmark link so k6 runs out-of-the-box on fresh volumes
INSERT INTO urls (id, short_code, long_url)
VALUES (100000000, '6LAze', 'https://www.google.com/search?q=system+design')
ON CONFLICT DO NOTHING;

SELECT setval('url_id_seq', (SELECT COALESCE(MAX(id), 100000000) FROM urls));