-- The existing bundle UUID identifies the archive. Each email grant has a separate secret.
ALTER TABLE download_bundle ADD COLUMN download_key uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE download_share ADD COLUMN download_key uuid NOT NULL DEFAULT gen_random_uuid();
