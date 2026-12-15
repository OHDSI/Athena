-- A warmup occupies the same worker slot as a user export, without a fake user or download.
CREATE TABLE bundle_warmup (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    worker text,
    heartbeat timestamptz,
    completed_key text
);
INSERT INTO bundle_warmup DEFAULT VALUES;
