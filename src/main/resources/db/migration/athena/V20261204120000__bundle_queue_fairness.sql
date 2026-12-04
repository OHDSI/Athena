CREATE SEQUENCE bundle_queue_claim_seq;

-- Claims are serialized across workers. Keep each owner's most recent turn even
-- after its ZIP is archived or a stale lease is requeued.
CREATE TABLE bundle_queue_turn (
    user_id bigint PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    last_claim bigint NOT NULL
);

CREATE INDEX download_bundle_outstanding_owner_idx ON download_bundle (user_id)
    WHERE status IN ('PENDING', 'GENERATING');
