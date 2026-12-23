-- Task 3.4 (v0.17.0): image clipboard (protocol v1.11, additive).
-- clip_history gains image_mime + image_b64 (NULL for text clips). The image
-- is stored inline as the base64 the pushing device sent (PNG/JPEG, 2 MB
-- decoded cap enforced in server.mjs); the mime is derived from magic bytes.
-- Existing rows are untouched. The server applies this at every boot with the
-- same pragma-check pattern (see migrate012 in server.mjs) — this file
-- documents the shape.
ALTER TABLE clip_history ADD COLUMN image_mime TEXT;
ALTER TABLE clip_history ADD COLUMN image_b64 TEXT;
