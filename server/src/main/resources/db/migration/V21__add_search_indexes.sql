-- Indexes for the two reads that scan every column of the catalog: the name search and the duplicates page.
--
-- Name search. The filter on the three texts of an asset folds BOTH sides with public.fold_text (SqlText.containsAssetText in
-- infra/db/SqlText.kt), the V4 unaccent followed by lower. unaccent is only STABLE, so an index cannot be built on it; fold_text is
-- the same fold declared IMMUTABLE, which is true for as long as the unaccent dictionary and its rules file are not replaced (see
-- .claude/docs/persistence.md "Search indexes (V21)": that needs a REINDEX). The dictionary is named and lower is qualified, so the
-- fold never depends on search_path.
-- COST 300 (the default of 100 is far below what a call takes): with the default PostgreSQL filtered a search of the duplicates
-- page through the whole duplicates index, a call per column (303 ms at a million columns), instead of using the trigram index (109 ms).
CREATE FUNCTION public.fold_text(text) RETURNS text
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE COST 300
    AS $$ SELECT pg_catalog.lower(public.unaccent('public.unaccent'::regdictionary, $1)) $$;

-- The LIKE pattern of "contains <needle>": the needle is folded FIRST and only then are \, % and _ escaped. unaccent turns some
-- other characters into those three (a fullwidth percent sign becomes %), so escaping before the fold would leave a live wildcard.
CREATE FUNCTION public.fold_contains_pattern(text) RETURNS text
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
    AS $$ SELECT '%' || replace(replace(replace(public.fold_text($1), '\', '\\'), '%', '\%'), '_', '\_') || '%' $$;

-- Duplicates page. The group of a column is its folded name and its type (DuplicateCandidates.kt, `foldedName`): this index holds
-- exactly the columns the page considers (`notAKey` there), in group order and by the table the group counts, so a group is counted
-- without a sort, and the columns of one group are found without a scan. `name` and `database_id` are carried only so that the page
-- is read from the index alone (`database_id` because the page leaves out the damaged databases and may be asked for one database):
-- PostgreSQL answers an index-only scan over an expression index only when every column the statement reads is in the index, the
-- ones inside the expression included, and without that the page reads every column's row in the order of the names, which is no
-- faster than the scan. A btree entry may not pass about 2.7 kB, and a name or a type is up to 500 characters of up to four bytes:
-- the columns with more than 600 bytes of either are not in the index (and so not candidates), which bounds an entry near 2.2 kB.
CREATE INDEX idx_assets_duplicate_group ON assets (REPLACE(LOWER(name), '_', ''), data_type, table_id) INCLUDE (id, name, database_id)
    WHERE kind = 'COLUMN' AND state = 'ACTIVE' AND NOT in_primary_key AND NOT in_foreign_key
        AND octet_length(name) <= 600 AND COALESCE(octet_length(data_type), 0) <= 600;

-- Trigram indexes for the same filter over the three texts it reads (name OR description OR db_comment, so all three or none are
-- of use). pg_trgm is a trusted extension: the role that owns the database may create it, which is the role of the compose stack,
-- the Kubernetes manifests and the tests. Where it may not (a managed database that has not allowed it, one that allow-lists
-- extensions, or a server without the contrib package) the search stays a scan, as it was, and the application starts: install
-- the extension and create the three indexes by hand (the statements below). The operator class is looked up in the schema the
-- extension is in, which need not be on the search_path.
DO $$
DECLARE
    trgm_schema text;
BEGIN
    CREATE EXTENSION IF NOT EXISTS pg_trgm;
    SELECT n.nspname INTO trgm_schema
      FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace WHERE e.extname = 'pg_trgm';
    EXECUTE format('CREATE INDEX idx_assets_name_trgm ON assets USING gin (public.fold_text(name) %I.gin_trgm_ops)', trgm_schema);
    EXECUTE format('CREATE INDEX idx_assets_description_trgm ON assets USING gin (public.fold_text(description) %I.gin_trgm_ops)', trgm_schema);
    EXECUTE format('CREATE INDEX idx_assets_db_comment_trgm ON assets USING gin (public.fold_text(db_comment) %I.gin_trgm_ops)', trgm_schema);
EXCEPTION WHEN insufficient_privilege OR undefined_file OR undefined_object OR feature_not_supported THEN
    RAISE WARNING 'pg_trgm is not available (%): name search stays a scan; see .claude/docs/persistence.md "Search indexes (V21)"', SQLERRM;
END
$$;
