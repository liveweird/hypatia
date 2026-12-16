-- The values an enumeration type allows, as a JSON array of texts in their declared order; NULL for every other type. They are part
-- of the type's definition, so they are structure, owned by the sync like the rest of it.
ALTER TABLE assets ADD COLUMN allowed_values TEXT NULL;
