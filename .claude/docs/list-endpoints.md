### List endpoint conventions

The generic rules are owned by `api-guidelines/API-GUIDELINES.md`; cite the rule IDs (API-LIST-*). The package that enforces them
is `server/src/main/kotlin/infra/paging/` (`Paging.kt`, `QueryParams.kt`, `PageResponse.kt`). Summary of what the code does:

- **Offset paging.** `page` (1-based, at least 1) and `pageSize` (default `DEFAULT_PAGE_SIZE` 20, at most `MAX_PAGE_SIZE` 100);
  anything else is `400`. The response is `PageResponse`: `{items, page, pageSize, total}`. `total` counts after the filters and
  before the page, and the count and the page rows are read on one predicate in one transaction, so they agree. A page past the
  end is empty, never an error. Cursor paging is not used.
- **Sorting.** `sort=field` or `sort=-field`, comma-separated, checked against a per-endpoint whitelist (`400` on an unknown field,
  an empty field or a repeated `sort`). `id` ascending is always appended as the last tiebreaker unless `id` is already sorted on,
  so a page boundary is deterministic. The sorting whitelist and the SQL ordering map are two lists in the same file and must
  agree: a whitelisted field without an expression is a programming error, not a `400`.
- **Filters.** Equality on the field's own name, camelCase. Booleans are strictly `true`/`false`, enums are exact constant names
  (`400` lists the allowed values), ids are non-negative integers. A blank value counts as absent. A repeated key is a `400`
  (`singleValue`), except for a parameter whose documented meaning is any-of, read through `repeatedValues` (today the asset
  `classification` and `owner` filters and the `linkKind` of the graph). Dependent filters are decided together (`feature` and `featureEnabled` on the users list).
- **Free text.** `q` is a case- and accent-insensitive substring, at most 200 characters (`searchText`). Both sides go through
  PostgreSQL `unaccent` and `lower` (`containsNormalized`, `infra/db/Sql.kt`; `persistence.md` "Search indexes (V21)" for the
  indexes behind it), and LIKE metacharacters are escaped, so the folding rules cannot drift between the query and the stored text. The asset search splits on whitespace into at most ten words;
  every word must match the name, the description or the database comment.
- **Naming and contract.** `Page`, `PageSize` and `Sort` are shared `#/components/parameters` in `documentation.yaml`, referenced
  from every list path; each list has one `*Page` schema. The sortable and filterable fields are documented on the path.

**Implementation shape.** A route calls `call.parsePaging(sortable, defaultSort)`; a service runs `count(*)` and the page rows
against one shared predicate (Exposed `applyPaging(paging, columns)` or, for hand-written SQL, `SqlText.page(paging)`), and returns
`paging.toPage(items, total)`. Expensive per-row facts (child counts, inherited classifications) are computed for the page's ids
only, after the page is chosen. Callers that already hold numbers (an MCP tool's arguments) use `validatedPage`, which speaks the
same messages.

#### Endpoints

| Endpoint | Sortable (default) | Filters |
|---|---|---|
| `GET /api/v1/assets` | `path` (default), `id`, `name`, `position`, `rowEstimate`, `dataType`, `byteLength`, `annotatedAt` | `kind` (default `TABLE`), `state` (`ACTIVE` default or `REMOVED`), `q`, `databaseId`, `schemaId`, `tableId`, `parentId`, `classification` (repeatable, any-of), `unclassified`, `owner` (repeatable, any-of), `unowned`, `origin`, `described`, `tableType`, `linked`, `toadieReference` (`ANY`, `SAME`, `USED_BY` or `NONE`: the references to Toadie in effect, own or from above; shared with the graph, `400` for another value), `dataType`, `hasWaitingSuggestions` (tables and columns only, `400` for another kind; the list's one question about suggestions: [catalog-model.md](catalog-model.md) "Suggestions") |
| `GET /api/v1/databases` | `id`, `name` (default), `engine` | `q` (name), `engine` |
| `GET /api/v1/databases/{id}/sync-runs` | `id` (default, descending) | none |
| `GET /api/v1/assets/{id}/events` | `id`, `timestamp` (default, newest first with a descending `id` tiebreaker) | none |
| `GET /api/v1/saved-queries` | `id`, `name` (default), `updatedAt` | none; the caller's own plus everyone's PUBLIC queries |
| `GET /api/v1/saved-filters` | `id`, `name` (default), `updatedAt` | `view`, required (the page; blank, repeated or unknown is `400`); the caller's own plus everyone's PUBLIC ones, none of a deleted account |
| `GET /api/v1/users` (ADMIN) | `id`, `name`, `email` | `name`, `email`, `role`, `feature` with `featureEnabled` |
| `GET /api/v1/integration-clients` (ADMIN) | `id` | none |
| `GET /api/v1/toadie-references` | none (a `sort` is `400`; `SAME` before `USED_BY`, then by the path of the asset, then `id`) | `blueprint` and `identifier`, both required (blank, repeated or over 100 and 200 characters is `400`), both compared without case through `lower` on both sides (`idx_asset_toadie_references_entity`; where Toadie is read, the names the entity has now, [catalog-model.md](catalog-model.md) "References to Toadie"); nothing linked is an empty page, never `404`; the page also carries `entity` |
| `GET /api/v1/owner-questions` | none (a `sort` is `400`; by the path of the asset, then `id`) | `state` (`OPEN`, the default, or `KEPT`), `databaseId`; an unknown database is an empty page; the rows are assets of any kind (`AssetPage`), REMOVED ones included ([catalog-model.md](catalog-model.md) "Owners to decide") |
| `GET /api/v1/lineage/checks` | none (a `sort` is `400`; by classification in the order of the registry, then by the path of the result, then by the source column) | `classification` (a key), `databaseId` (the result's), `state` (`TO_CHECK`, the default, `EXEMPT` or `SILENT`); an unknown classification or database is an empty page; its bounds are in [catalog-model.md](catalog-model.md) "Results to check" |
| `GET /api/v1/duplicate-candidates` | none (a `sort` is `400`; largest group first) | `q`, `databaseId` |
| `GET /api/v1/suggestions` | `path` (default; within an asset by what is suggested, so that rivals stand together), `id`, `createdAt`, `decidedAt` | `status` (default `PENDING`), `kind`, `condition` (pending only, `400` with another status), `databaseId`, `schemaId`, `tableId` (these judge the asset, a link's source), `assetId` (either end), `classification` (a key), `clientId`, `linkFromId`, `linkToId`, `linkKind`, `linkAction` (the suggested links of one line of the graph's overlay, `catalog-model.md` "Suggested links on the graph"), `q` (the asset's name or the suggested text); a suggestion of a DELETED asset is in no answer |
| `GET /api/v1/suggestions/counts` | unpaged: `{items: [{assetId, pending}]}`, one entry per given table or column, in the order of the ids | `assetId`, required, repeated, 1 to 100 (a repeated parameter that is not a filter, as `upstreamOfId` and `downstreamOfId` of the lineage read are) |
| `POST /api/v1/query` | none; always by path | `page` and `pageSize` travel in the request body |

The asset filters are shared with the graph (`AssetFilter.kt`), except `hasWaitingSuggestions`, which only the list reads: the list and `GET /api/v1/graph` read the same
`q`, `databaseId`, `schemaId`, `classification`, `unclassified`, `owner`, `unowned`, `origin`, `described`, `tableType` and `toadieReference` parameters, and the graph's
nodes are the rows the list would return for them. A classification filter matches an asset that carries the classification itself
or inherits it from its table, schema or database, or, for a table, through one of its columns (`classified()`); `origin` matches
likewise through a table's columns; `owner` and `unowned` judge the owner in effect, the one a team of Toadie gives included (`ownedBy()`: a column has its table's); `toadieReference` judges the references to Toadie in effect (`toadieReferenced()`: the asset's own and those above it, nothing below). Which of these facts exist and what they mean is in [catalog-model.md](catalog-model.md).

Unpaged on purpose: `GET /api/v1/classifications` and `GET /api/v1/owners` (short curated registries, at most 100 and 500), `GET /api/v1/switches` (one item for each switch), `GET /api/v1/assets/{id}/links`, `GET /api/v1/assets/{id}/toadie-references` (at most 50 of its own and 50 from each level above: 150), `GET /api/v1/toadie/entities` (at most 20, with `truncated`), `GET /api/v1/toadie/relations` (at most 200 names, the most frequent first), `GET /api/v1/assets/{id}/duplicate-candidates` (at most 50), `GET /api/v1/assets/{id}/lineage-checks` (at most 200, with `truncated`), `GET /api/v1/graph`
(at most `MAX_GRAPH_NODES` nodes, depth at most `MAX_GRAPH_DEPTH`, and a `truncated` flag), `GET /api/v1/lineage` (at most `MAX_LINEAGE_TABLES` tables, `MAX_LINEAGE_FLOWS` flows and `MAX_LINEAGE_LINKS` links, depth at most `MAX_LINEAGE_DEPTH` each way, and with a focus the repeated `upstreamOfId` and `downstreamOfId`, at most `MAX_LINEAGE_OPENED` values each, which name tables to step one further from and are no filters, what only they bring being the first left out; with `truncated` and `linksTruncated`; its owners and classifications are those of these tables and columns, at most `MAX_LINEAGE_MARKS` marks and `MAX_LINEAGE_CHECKS` results to check or decided about, with `classificationsTruncated` above either), `GET /api/v1/lineage/paths` (at most `MAX_LINEAGE_PATHS` paths of at most `MAX_LINEAGE_PATH_STEPS` steps, over at most `MAX_LINEAGE_PATH_PAIRS` pairs, with `truncated`; the rows come out of a search that stops at its bounds, so there is no total to page by; what is to check under its steps is at most `MAX_LINEAGE_CHECKS` findings, with `checksLeftOut`), `GET /api/v1/overview`, `GET /api/v1/query/vocabulary`, `GET /api/v1/graph/positions` (the caller's own at one level, at most `MAX_KEPT_GRAPH_POSITIONS`, 5,000, which the saves hold to). A new unpaged list states
its bound in the contract; an unbounded one is paged.

`GET /api/v1/suggestions` reads its `condition` (`SUGGESTION_CONDITION` in `suggestions/SuggestionReads.kt`, the one definition a decision judges with too: [catalog-model.md](catalog-model.md) "Suggestions") only for the rows of the page, unless `condition` filters, when it is evaluated for every pending row.

The query language filters through its own text, not through list parameters: [query-language.md](query-language.md).

**A new list endpoint** declares its sort whitelist and default, its filters (each a typed parser from `QueryParams.kt`), reads
count and rows in one transaction, registers the shared `Page`/`PageSize`/`Sort` parameters in the contract, and ships a test for
the `400` paths (page 0, page size 101, unknown sort field, repeated scalar key, blank filter), the default order and a
page boundary.
