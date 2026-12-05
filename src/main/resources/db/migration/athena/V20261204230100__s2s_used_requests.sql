CREATE TABLE s2s_used_requests (
    client_id text NOT NULL,
    request_id uuid NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (client_id, request_id)
);

CREATE INDEX s2s_used_requests_expiry ON s2s_used_requests (expires_at);
