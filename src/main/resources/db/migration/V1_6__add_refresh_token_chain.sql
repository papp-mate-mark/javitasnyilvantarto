-- Refresh token rotation is a chain rather than an immediate swap: the old token
-- points at the token that superseded it (superseded_by_id) and the new token back
-- to the one it came from (supersedes_id). /api/auth/refresh-v2 uses the chain so a
-- client that lost the response can retry, and /api/auth/refresh-ack expires the old
-- token once the client confirms receipt.
ALTER TABLE refresh_tokens ADD COLUMN superseded_by_id INTEGER REFERENCES refresh_tokens(id);
ALTER TABLE refresh_tokens ADD COLUMN supersedes_id INTEGER REFERENCES refresh_tokens(id);
