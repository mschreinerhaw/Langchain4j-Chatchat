-- Apply to the ChatChat api database. Existing data is preserved.
BEGIN;
ALTER TABLE ds_domain_skill ADD COLUMN IF NOT EXISTS compilation_error varchar(2000);
ALTER TABLE ds_domain_skill ADD COLUMN IF NOT EXISTS compilation_status varchar(24);
ALTER TABLE ds_domain_skill ADD COLUMN IF NOT EXISTS native_metadata_json text;
ALTER TABLE ds_domain_skill ADD COLUMN IF NOT EXISTS native_source_id varchar(64);
ALTER TABLE ds_domain_skill ADD COLUMN IF NOT EXISTS runtime_compilation_enabled boolean;
ALTER TABLE ds_python_script ADD COLUMN IF NOT EXISTS last_test_evidence_json TEXT;
COMMIT;
