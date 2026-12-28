-- The decisions about the results of one SOURCE column, which the page of that column reads (`GET /api/v1/assets/{id}/lineage-checks`
-- with `as=SOURCE`; `catalog/LineageSilentDecisions.kt`). `uq_lineage_exemptions_flow` of V24 starts with the result, so it finds
-- the decisions of one result and not those of one source without reading it whole. The index holds the whole flow and not the source
-- alone: PostgreSQL would prefer a shorter one also for finding the decision about ONE flow, and then read every decision about the
-- source for each of its results. Building it blocks writes to the table for as long as it takes.
CREATE INDEX idx_lineage_exemptions_source ON lineage_exemptions (from_id, to_id, classification_id);
