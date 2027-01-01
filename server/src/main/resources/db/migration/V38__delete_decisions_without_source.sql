-- A person's decision that a result does not need a classification of its source (V24) is deleted with the database of the source
-- too, from this version on (`catalog/LineageExemptions.kt`; `.claude/docs/catalog-model.md` "Results to check"). Before, it stayed
-- when the source left the catalog: it could never apply again, a database that was added anew has other columns, and no read showed
-- it. Those that were left behind so are deleted here, without a history line. A decision whose source is in the catalog stays,
-- also where the column was removed by an import: it speaks again when the column is back.
--
-- Locks and cost: row locks on the rows that go, and one reading of the decisions and their sources. No table changes.
DELETE FROM lineage_exemptions e
 USING assets a, databases d
 WHERE a.id = e.from_id AND d.id = a.database_id AND d.marked_as_deleted;
