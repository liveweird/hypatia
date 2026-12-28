-- Which relations of Toadie mean use: the entities that have one of them to what an asset is the same as are said to use it
-- (`.claude/docs/catalog-model.md` "References to Toadie", "Who uses it"). The default names Toadie's own.
--
-- Locks and cost: `toadie_connection` has one row. ADD COLUMN with a constant default takes an ACCESS EXCLUSIVE lock and rewrites no
-- row; the CHECK reads that one row under it.
ALTER TABLE toadie_connection
    ADD COLUMN usage_relations TEXT[] NOT NULL DEFAULT '{uses,produces_datasets,consumes_datasets}',
    ADD CONSTRAINT ck_toadie_connection_usage_relations
        CHECK (cardinality(usage_relations) <= 20 AND array_position(usage_relations, NULL) IS NULL);
