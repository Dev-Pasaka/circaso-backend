-- One person, one identity (decided 2026-12-31). identity_key is made from the document's own number, which on an ID
-- card is the serial number: the same person on a passport or a replaced card got another key, and so past a block.
-- person_key is the same kind of HMAC made from the country and the national ID number, which every document of theirs
-- carries. It is added beside identity_key, which stays and is still checked: nobody barred by it is let back in.
-- Rows from before this have none until they are read from the provider again (ramp.md → "One person, one key").
ALTER TABLE ramp.verifications ADD COLUMN person_key text;
CREATE UNIQUE INDEX verifications_person_key ON ramp.verifications (subject_kind, environment, person_key)
    WHERE person_key IS NOT NULL;
COMMENT ON COLUMN ramp.blocks.identity_key IS 'an identity key or a person key (both HMACs), never a document or ID number';
