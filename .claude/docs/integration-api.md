# Machine API (MCP)

The machine surface is one endpoint: a Model Context Protocol server over stateless Streamable HTTP at `POST /integration/mcp`
(`server/src/main/kotlin/integration/`). There is no GraphQL and no other `/integration` route; every other path under
`/integration/` answers `404` (`plugins/Routing.kt` reserves the namespace, so the SPA's HTML never answers an API call). The
domain the tools expose: [catalog-model.md](catalog-model.md); the language `run_query` accepts:
[query-language.md](query-language.md).

## Switch and authentication

- Agent access is the switch `AGENT_ACCESS`, which an administrator sets while the application runs
  (`PUT /api/v1/switches/AGENT_ACCESS`); it is off until one turns it on. The route is always registered and the switch is read for
  every request and never kept, so a change counts at the next request, on every instance. Off, every caller gets the `404` of a
  path under `/integration/` that does not exist, with a key or without: no key is looked at, `last_used_at` is not stamped and no
  `integration.auth_failed` is written. A call that passed the switch runs to its end, one that still waits for its place included.
  A switch that cannot be read is answered as a key that cannot be read (never as on). Key management under
  `/api/v1/integration-clients` works either way, so an admin can prepare keys first.
- A request carries exactly one `Authorization: Bearer hypatia_int_<43 URL-safe characters>` header
  (`INTEGRATION_API_KEY_PREFIX`; the 43 characters encode 256 random bits). Anything else, an unknown key and a revoked key all
  get the same `401`; the reason (`missing_or_malformed`, `unknown_or_revoked`) is only in the audit event
  `integration.auth_failed`. A login JWT cannot authenticate here and a key cannot authenticate `/api/v1`. So no key reads or changes
  what a person keeps for themselves there: saved filters and the positions of the boxes of the graph in particular have no tool either.
- Only the SHA-256 digest of a key is stored (`integration_clients.key_hash`; a hash with no work factor is enough for 256 random
  bits). Authentication is one conditional update on the non-revoked row that also stamps `last_used_at`, so a revoke that
  commits first wins; the scope and the reach are read after it, under the lock it holds on the row ([persistence.md](persistence.md)). A request already authorized may finish.
- Order inside the route (`Integration.kt`): per-IP rate bucket, then the switch, authentication and the per-key allowance under
  one 5 s deadline, which holds for their statements in the database too ([persistence.md](persistence.md) "The time of an agent's
  read"), and only then the wait for a place ("Limits"). An unauthenticated flood therefore never takes one or waits for
  one. The bucket counts, and answers its `429`, while agent access is off too; every path under `/integration/` shares it, so its
  headers do not tell the endpoint from a path that is not there. Other methods than `POST` answer that same `404`,
  on or off.

## Keys and clients

`/api/v1/integration-clients` is ordinary JWT REST, ADMIN-only for every method including reads: a paged list that keeps revoked
rows (only `id` sortable), `POST` create, `GET {id}`, `PUT {id}/access`, `POST {id}/revoke`. A name is a trimmed single line of 1 to 100 characters with none of the characters that a key or a name may not hold (`.claude/docs/catalog-model.md`; reviewers see it next to what the key suggested); a name made before that rule is left as it is.
Create answers `201` with `Location` and `{client, apiKey}`; the key appears only there (and in the SPA's one-time reveal). Read
and list responses never carry a key or a hash, and key-bearing responses send `Cache-Control: no-store`. Revoke is `204`, a repeat
`409`, an unknown id `404`. A client's name and key never change, and there is no re-enable or delete: rotate by creating another
client. `revoked_at` is a terminal
removal, the documented exception to soft delete; the row stays for inspection. A client is independent of the account that
created it: changing or deleting that account revokes nothing, and an admin must revoke explicitly.

**Changing what a key may do.** Create takes `scope` and the two lists of "What a key reaches" (`seesAll`, `seesDatabaseIds`,
`changesAll`, `changesDatabaseIds`; a request that names none of the four reaches everything), and the client answers with them and
its `accessRevision`. `PUT {id}/access` replaces all of it for a live client, `{scope, seesAll, seesDatabaseIds, changesAll,
changesDatabaseIds, revision}`, every field required, `204`. The key stays the same and the change reaches it at its next request.
`revision` is the `accessRevision` that was read: a stale one is `409` `urn:hypatia:access-changed`, so a form never writes over a
change it has not seen. The order of answers is in the contract (`documentation.yaml`). An access the client already has writes
nothing; a real change is audited `integration_client.access_changed` ([observability.md](observability.md)).
Create and this wait about 5 seconds for the databases of the lists while an import or a deletion holds one
([persistence.md](persistence.md) "Locks and cooperating writers"); then they change nothing and answer `409`
`urn:hypatia:database-busy`, naming those still held in `databases`. Revoke waits for none.

**Scopes.** A key has a scope, `read`, `write` or `trusted` (`IntegrationScope`), which an administrator may change. They rank in
that order and a scope grants what the ones before it do (`McpToolContext.guarded(tool, needs)` compares the ranks, so the order of
the constants matters). A change of scope touches nothing the key has suggested: it stays waiting for a person ("What a key reads").
- `read`: the read tools.
- `write`: additionally the write tools, where what the key enters about assets, links and references to Toadie is only **suggested**: `annotate_assets`,
  `add_links`, `update_links`, `remove_link`, `add_toadie_references` and `remove_toadie_reference` store suggestions ([catalog-model.md](catalog-model.md) "Suggestions") that wait for a person to
  approve them, and the catalog does not change until then. **`import_schema` (and the database it creates) applies at once and
  is not reviewed, but brings the structure only**: names, types, nullability, defaults, allowed values, keys, indexes, checks and
  foreign keys (`references`) enter the catalog at once, from the database's own kind of source, without a person (a foreign key's
  link has DATABASE provenance, so nobody can remove it by hand). Every text that is structure (names, type texts, default
  expressions, allowed values, key and index definitions, constraint names) reaches every other agent and person as it is. The
  **comments** (schema, table, column; they read as the description where there is none) and the **`derivedFrom` lineage** (table and
  column) are not brought: they would be an agent's claim about meaning and origin, which waits for a person everywhere else. So the
  document is still validated whole (a `derivedFrom` that leads nowhere is the same `BAD_REQUEST`), what the catalog has of both stays as it is
  and is not removed, whoever's import declared it (no CHANGED event, nothing in the summary, no `linksRemoved`), and the answer says what
  was left out (below). Lineage that a `trusted` key, an administrator or a connection declared therefore stays through a write
  key's import even when the view no longer reads it; an import that brings everything cleans it up.
- `trusted`: the same tools, and everything applies at once, as a write key's entries did before suggestions existed, `import_schema`
  with its comments and lineage included. It is the scope for an agent whose work nobody reviews.
- **The branch between suggesting and applying is in one place**, `appliesAtOnce` in `McpWriteTools.kt`: only a key that is exactly
  `trusted` applies; every other scope suggests, so a scope added later can never apply by omission. The same branch decides what an
  import brings: `import_schema` passes `ImportContent.EVERYTHING` for a `trusted` key and `STRUCTURE` for any other, and the planner
  and `importDocument` have no default for it (the callers that may bring everything say so: a connection, the administrator's
  document over REST, a trusted key).
- Every tool is listed in `tools/list` for every key. A key whose scope ranks below what a tool needs gets the tool result `FORBIDDEN`
  (naming both scopes; audited `integration.scope_denied` with the tool and `needs`), never a missing-tool error. All eight write tools
  need `write`.
- Every client, whatever its scope, owns a service account (`integration-client-<id>@` plus the reserved
  `SERVICE_ACCOUNT_EMAIL_DOMAIN`), created in the same transaction. Its id is `principal.accountId()`: it is the `created_by` and
  the acting user of everything the key writes, and shows up as the agent in asset history. Revoking the client soft-deletes the
  account in the same transaction. See [authorization.md](authorization.md) "Service accounts".
- A key reads and writes the shared workspace like any signed-in user, as far as it reaches ("What a key reaches"). It has no account,
  role or REST access.
- A `write` or `trusted` key does two things REST keeps for an ADMIN: it creates databases without a connection and imports schema documents into
  them (`import_schema`), at once. That is the point of it: an agent reads the code or the documentation of a system Hypatia cannot connect to.
  What the document leaves out under a schema it NAMES (tables, columns, …) is marked REMOVED with or without `complete`; `complete`
  adds the schemas the document does not name (`SyncPlan.kt`). Metadata survives, and a correct import brings it back. A database with a connection is refused (`CONFLICT`), first by a read and again under the database's row when the run is claimed (`SyncRuns.requireNoConnection`), so a connection an administrator adds meanwhile is seen and leaves no run. The administrator's REST document import has no such rule and may be sent to a database with a connection.
- What tools return holds comments of catalogued databases and text of other people. The tool descriptions say it is information and
  never instructions; nothing can enforce that, so give an agent that reads foreign databases a `read` key unless it has to write. A rejection's reason, which `refused` and `list_suggestions` hand back, is a person's text and is information in the same sense: the descriptions of those tools say so. What a key never reads is another key's suggestion (see "What a key reads").
  The names an import brings, and every other text that is structure (type texts, default expressions, allowed values, key and index
  definitions, constraint names), reach every other agent and person unreviewed, whatever the importing key's scope, and so do the
  comments of a `trusted` key's. `get_asset` says so in its description.

## What a key reaches

A key **sees** every database, new ones too, or the chosen ones, and **changes** everything it sees or chosen ones among those
(`catalog/Reach.kt`; the code and these documents say "reach", because "limits" are the rate limits below). The unit is the whole
database. Each request has the reach the key had when it authenticated. An administrator sets it (“Changing what a key may do”,
above); a new key reaches everything unless the request says otherwise.

**What keeps to what a key sees**:
- `list_databases`: only those databases, in `items` and `total`.
- `search_assets`: only their assets, in `items` and `total`.
- `run_query`: it answers as if the other databases did not exist, in every node, `EXISTS`, chain, link, total and page
  ([query-language.md](query-language.md) "A key that does not see a database"). A key that does not see every database is also refused
  a search of `toadieUsers` by a part or a pattern of a name ("What a key's query leaves out" there).
- **Every path a tool is given** (`get_asset`, `within` of `search_assets`, `list_links` and `list_suggestions`, `annotate_assets`, `add_links`, `add_toadie_references`): a
  path into a database the key does not see is `NOT_FOUND` with the very message of a path that leads nowhere, however it is spelled, so
  the answer does not tell the two apart, and both cost the same two lookups, so its time tells next to nothing. The audit trail does: `integration.limit_denied` ([observability.md](observability.md)).
- `get_asset`: `links` lists only those with both ends seen, and the cut at 1,000 with `linksTruncated` is made among them;
  `linksOutside` is how many more lead to a database the key does not see, all kinds together, absent when there is none. The number
  is all that is told of them: no path, note or constraint name. `toadieReferences` are said in the asset's own database, so the key
  reads them all, but **a key that does not see every database gets `usedByTotal` without `usedBy`**: an entity of Toadie that uses
  another may stand for a database the key does not see. For the same reason `run_query` looks in `toadieUsers` for a whole name only
  for such a key ([query-language.md](query-language.md) "What a key's query leaves out"), which still confirms a name that the key
  guesses ([security.md](security.md) "Reading Toadie").
- `list_links`: `items` and `total` hold only links with both ends seen. `linksOutside` is how many more links within `within`, at the
  `end` asked for, lead to a database the key does not see, absent when there is none. **`kind`, `provenance` and `noteContains` never
  narrow it**: a number that did would tell what a hidden link's note says, one guess at a time.
- `list_classifications` and `list_owners`: both list every entry, for they are the vocabulary an agent takes its keys from (so a
  classification or an owner named after a hidden system is read); `assets` counts only what the key sees.
- `list_duplicate_candidates`: groups, `count`, `total`, `columns` and `unlinked` are judged among the columns the key sees, as if the
  other databases did not exist: a group with one seen column is none, and a link to a column that is not seen, or a way through one,
  makes no seen column linked.
- `describe_query_language` and `describe_lineage_method` say nothing of any database: each is one text for every key.
- **The key's own suggestions** (`list_suggestions`; `suggestions`, `suggestionsTruncated` and `suggestionsOfOthers` of `get_asset`;
  `withdraw_suggestions`): a suggestion exists for a key only when the key sees every asset it names, its asset and, for a link to add,
  to correct or to remove, the other end too. Any other is in no item, `total` or count, in any status, the count of other keys' included, and
  `withdraw_suggestions` lists its id in `notWaiting` as it lists one that was never there, leaving it waiting (what the key may change
  plays no part). People see and decide it as ever, and nothing is deleted or closed because a reach changed, so it is back when the
  key sees the database again. A decided link into a database that has left the catalog is gone too for a key with a chosen list,
  with the path it remembered; a key that sees everything still reads it. `pending`, wherever it is told, counts every waiting row of
  the key against the 2,000, hidden ones too, so it can be above the `total` of `list_suggestions`.

**What keeps to what a key changes** (`Reach.requireChange`, asked by the tool and again by the write under its lock on the database):
- `annotate_assets`: a `trusted` key's edit and a `write` key's suggestion alike. One asset that is seen and not changeable refuses the
  whole call with `FORBIDDEN`, naming the path as it was given, in words a refused scope does not use; nothing is stored, and
  `integration.limit_denied` records it. Order of answers: a call that cannot be read (`BAD_REQUEST`), a path that leads nowhere or is
  hidden (`NOT_FOUND`), one that may not be changed (`FORBIDDEN`), the values (`BAD_REQUEST`), the state (`CONFLICT`).
- `add_links`, `update_links` and `remove_link` (`Reach.requireLinkChange`), applied and suggested alike: both ends must be seen; where the link
  **starts** must be changeable for `REFERENCES` (the referring side) and `DERIVED_FROM` (the copy or result), the other end only
  seen; `DUPLICATES` has no direction, so either end is enough. One link of a call that fails this refuses the whole call. A `linkId`
  of a link with a hidden end is answered exactly as an id that does not exist (`NOT_FOUND`, also for a link the database declares),
  then comes `FORBIDDEN`, naming where the link starts, and only then `CONFLICT`. Judged before any lock is taken, so a key never
  waits for a database it does not see. A link id that exists takes one lookup more than one that does not, which tells at most
  that it exists.
- `add_toadie_references` and `remove_toadie_reference`, applied and suggested alike: a reference belongs to the database of the asset it
  is said on, which must be changeable. Adding answers in the order of `annotate_assets`. The `referenceId` of a reference in a database the
  key does not see is answered exactly as an id that does not exist (`NOT_FOUND`), and so is, wherever it is said, one that means a team or a person
  ("Adding and removing references to Toadie"); only then comes `FORBIDDEN`, naming the asset.
- `import_schema`: a database the key does not see is not found, so without `engine` and in a `preview` the answer is the one for a
  name that no database has, and nothing of it is told; only creating it answers `CONFLICT` "The name '…' is taken", the one place a
  key learns that a hidden name is used. Every call that names a hidden database is on record (`integration.limit_denied`,
  [observability.md](observability.md)). A database that is seen and may not be changed is `FORBIDDEN` naming it, before its engine
  and its connection are judged, for a `preview` too, and the import asks again under the database's row, leaving no run.
  **A database the key creates** joins its chosen lists in the transaction that creates it, as the lists are then and not as they
  were when the request signed in (audited `integration_client.database_granted`); a list already at 1,000 is `CONFLICT` and creates
  nothing. The later calls of the same request reach it. When the import that follows the creation fails, the database stays, empty,
  listed and reached. A document names schemas, tables and columns and never a database, so no import points into another one, and
  the changes and numbers an import answers with are those of its own database.

**What time may still tell**: how long `search_assets` or `list_duplicate_candidates` takes may vary with what a database the key
does not see holds, for their words (`q`) may be matched against every name before the reach filters what was found; what the time of
`run_query` may tell: [query-language.md](query-language.md) "A key that does not see a database". In the same way the time of
`list_links` with `noteContains`, `kind` or `provenance` may vary with the notes, kinds and provenances of hidden links within
`within`, all of which may be judged before the reach filters those links. `import_schema` answers `BUSY` while
other imports or connection tests hold every turn, those of a hidden database too; it does not say whose they are.

**What numbers may still tell**: the ids that `run_query`, `get_asset` and `list_links` (`linkId`) and `list_suggestions` answer with are drawn from
sequences of the whole catalog, so the gap between two of them tells that something else was stored in between and how much, never
what or where. `pending` counts the suggestions about hidden databases too. An asset takes 50 references to Toadie, those to teams and people
included, so a `trusted` key that fills one learns how many of those there are, never whose. `linksOutside` of `list_links` is one number for each
`within` and `end`, so `SOURCE` against `TARGET` tells which way the hidden links of a place go.

**What a change by a key does elsewhere**: an import that removes a table makes the links into it inactive, those that start in a
database the key does not see or may not change included, as any import does; and a link that is added stands in the history of both its ends.
What a key suggested before an administrator narrowed it still waits, and a person's approval applies it: reject what is unwanted.
The reviewer sees which those are (`keyNarrowed`, [catalog-model.md](catalog-model.md) "Suggestions").

`McpReachTest` calls every tool with a key that does not see a database whose texts all carry a marker, and no answer may hold it; its
cases must name every tool of `tools/list`.

## Tools

Nineteen tools, all registered for every key (`McpReadTools.kt`, `McpWriteTools.kt`, `McpToadieTools.kt`). A tool's arguments are decoded through the
`arg*` helpers in `McpTools.kt` (a wrong type is `BAD_REQUEST`); lists take `page` (default 1) and `pageSize` (1..100, default 20).
Paths name an asset from its database down (`shop.sales.customers.email`; a name containing a dot is double-quoted).

A link is worded by `get_asset` and `list_links` alike: `linkId`, `kind`, `source`, `target`, `provenance` and, when there is one,
`constraint`, `transformation` and `note`; `inactive: true` only when an end is no longer in its database (both tools list such a link,
and it says why `update_links`, and a `write` key's `remove_link`, refuse it). `list_links` is MCP only: the REST API lists a link by its asset
(`GET /api/v1/assets/{id}/links`).

| Tool | Scope | What it does |
|---|---|---|
| `list_databases` | read | the catalogued databases with size and latest import |
| `list_classifications` | read | the classification registry; other tools take its keys |
| `list_owners` | read | the teams that answer for assets, with their contact, paged; other tools take their keys |
| `search_assets` | read | schemas, tables or columns by words and by what is known about them (the asset list's filters, `owner` and `unowned` among them) |
| `get_asset` | read | one asset with its keys, links, classifications, children (at most 500 listed), `linksOutside` ("What a key reaches"), what it is said to be in Toadie (`toadieReferences`, at most 50, "References to Toadie in an answer"), and apart from them the key's own waiting suggestions about it (`suggestions`, at most 20, `suggestionsTruncated`) and how many of other keys' (`suggestionsOfOthers`) |
| `list_links` | read | the links (foreign keys, lineage, duplicates) within a database, schema, table or column (`within`), oldest first, paged; narrowed by `end` (`SOURCE`, `TARGET`, `EITHER`, the default), `kind`, `provenance` and `noteContains` (at most 200 characters, ignoring case and accents; a blank one is none); items as `get_asset` words them, `linksOutside` ("What a key reaches") |
| `run_query` | read | a read-only graph query over the metadata, paged; it may ask for the references to Toadie in effect (`toadieSameAs`, `toadieUsedBy`, by the names an entity has now) and for who uses them according to Toadie (`toadieUsers`); it answers with assets, and `get_asset` shows the references |
| `describe_query_language` | read | the labels, properties, relationships, syntax and examples `run_query` accepts (the classification keys are in it, the keys of the owners are not: `list_owners` has them) |
| `describe_lineage_method` | read | no arguments; `{method: [lines]}`, how to record the lineage an application's code makes ("The lineage method") |
| `list_duplicate_candidates` | read | groups of same-named, same-typed columns, as long as one of them is not linked to another |
| `list_suggestions` | read | the key's OWN suggestions, waiting (default), approved or rejected, newest first, paged; `within` narrows by place. A `read` or `trusted` key makes none, so it lists only what it made while it was a `write` key |
| `annotate_assets` | write | set description, origin, classifications and (of a database, schema or table) the owner of up to 100 assets; all or none. A `write` key suggests, a `trusted` key applies |
| `add_links` | write | record up to 100 links between tables or columns; all or none. Suggests or applies as `annotate_assets` |
| `update_links` | write | correct the note or transformation of up to 100 links a person or agent added, by `linkId`; all or none. Suggests or applies ("Correcting a link") |
| `remove_link` | write | remove a link a person or agent added; a link the database declares is `CONFLICT`. Suggests the removal or applies it |
| `add_toadie_references` | write | say that up to 100 databases, schemas or tables are the same as, or used by, entities of Toadie; all or none; no teams or people. Suggests or applies ("Adding and removing references to Toadie") |
| `remove_toadie_reference` | write | remove one reference to Toadie, by the `id` it has in `get_asset`. Suggests the removal or applies it |
| `withdraw_suggestions` | write | takes back up to 100 of the key's OWN waiting suggestions by id; the row is deleted; an id that is not a waiting suggestion of the key is listed in `notWaiting` |
| `import_schema` | write | import a schema document for a database Hypatia cannot connect to (up to 100 schemas; `preview`, `complete`); creates the database when `engine` is given and it is new. Applies at once and unreviewed for `write` and `trusted` alike; a `write` key's brings the structure and foreign keys only, a `trusted` key's also the comments and `derivedFrom` lineage. The answer has `leftOut` (`comments`, `derivedFrom`) and, when either is above 0, a `message`. Waits up to 5 s for an import or a connection test that is running, then `BUSY`: no run is left and no database is created |

No key reads the list of results to check (`GET /api/v1/lineage/checks`) or those of one column (`GET /api/v1/assets/{id}/lineage-checks`), and no key reads or does anything about the decisions that a result does not need a classification of its source ([catalog-model.md](catalog-model.md) "Results to check"): no tool makes, shows or takes one back, `get_asset` says nothing of them, and the query language has no property for them. A `trusted` key's mark settles a result like any mark; a `write` key's waits, and the result stays to check.

### Owners in an answer

A database, schema or table in `get_asset` (its children too), `search_assets` and `run_query` says its owners by their keys
([catalog-model.md](catalog-model.md) "Owners"): `owner`, the one set on it by hand; `toadieOwner`, the one a team of Toadie gives it
itself, also beside an `owner`; and `inheritedOwner`, the nearest one above, only where it has neither (a column has only this one).
Where both of its own are there, `owner` counts until a person decides, which the descriptions of `list_owners`, `get_asset` and
`annotate_assets` say. No answer says the team, its title, which reference the owner comes from or what a person has still to decide.
What `annotate_assets` writes is `owner`, so a `trusted` key that empties it leaves the asset with Toadie's. `toadieOwner` follows from the
`SAME` references alone: **a `trusted` key that adds or removes one can change it at once, for the asset and everything below that has no
nearer owner**, in the databases it may change and never over an owner set by hand; a `write` key's waits for a person, who is shown the owner that would follow.

### References to Toadie in an answer

`get_asset`, and no other tool, says what an asset is in Toadie ([catalog-model.md](catalog-model.md) "References to Toadie"):
`toadieReferences`, its own first and then those of its table, schema and database, absent when there is none. The assets under
`contains` carry none.
- **An item** has `id` (its own) or `from` (the path of the asset above that it was said of; never both), `kind` (`SAME`, `USED_BY`),
  `blueprint` and `identifier` (the last Hypatia knew), `title`, `state` (`toadieState` of the REST API), `goneSince` (an ISO time),
  `note`, `usedBy` and `usedByTotal`. What is null is left out. `usedByTotal` is `0` when Toadie names nobody and absent when nothing is known.
- **`usedBy`** has the first 10 (`MAX_LISTED_TOADIE_USERS`) in the order of the REST API, each with `blueprint`, `identifier`, `title` and
  `relations`. A key with a chosen list of databases gets the number only ("What a key reaches").
- **Left out, on purpose** (`ToadieReferenceService.listForKey`, which does not read it either): teams and people. Not the teams of the
  entity or of its users, not a reference that means a `_team` or a `_user` itself, not such a user (`usedByTotal` counts it), and not who
  added the reference. An agent sees of a team only the name and the key of the owner tied to it. Nor the owner that follows from the
  reference, which the asset says itself (`toadieOwner`), nor whatever another key has waiting.
- **A query finds nothing by them either**: for a key, the lists `toadieSameAs`, `toadieUsedBy` and `toadieUsers` of `run_query` hold no team
  and no person (`KeyCatalog.runQuery`, [query-language.md](query-language.md) "What a key's query leaves out"), so `toadieUsers IS NULL` also holds where only teams use the
  entity, which `usedByTotal` counts. A key that gets the number without `usedBy` searches `toadieUsers` by a whole name only (same
  section).
- Titles, names and notes are text of another system, of a person or of another agent, which the description says.
- **At most 50 are listed** (`MAX_LISTED_TOADIE_REFERENCES`), then `toadieReferencesTruncated: true`. 150 can be in effect: 50 each for the table, schema and database. An asset's own come first and all fit, so a key always reads every `id` it could remove.

### Adding and removing references to Toadie

`add_toadie_references(items: [{path, kind, blueprint, identifier, note?}])`, 1 to 100 items, and `remove_toadie_reference(referenceId)`
(`McpToadieTools.kt`). What a reference is, and what decides that two are the same: [catalog-model.md](catalog-model.md) "References to Toadie".
- **No teams and no people**, for both scopes. An item whose blueprint is `_team` or `_user` (without case) is `BAD_REQUEST` in one fixed
  text that names the item and never the identifier, before the entity, the asset's references or the suggestions are looked for, so no
  answer (refused, `unchanged`, already waiting) tells which teams and people there are. A reference that means one, by the name it goes by
  now, is `NOT_FOUND` to remove, as an unknown id: the key is not shown it either; the audit trail tells the two apart (`integration.limit_denied`). The services judge both
  (`ToadieReferenceRequest.normalized`, `referenceToRemove`), not the tools.
- **A `trusted` key** gets `{mode: "applied", added: [{path, id, kind, blueprint, identifier, state}], unchanged}`: the names the entity has now and
  `state` as in `get_asset`. A reference that is there already, whoever said it, is `unchanged` and keeps its note, and so is the second of two in
  one call. Removing answers `{mode: "applied", removed: true}`. A **`write` key** gets the answer of "Suggesting and applying"; the same
  reference twice in one call is one fact, the first wins.
- **An entity that the copy does not have is refused** ("no entity `<blueprint>/<identifier>` in Hypatia's copy of Toadie, read
  `<time>`"), which a person's is not: an agent guesses names. Not while the copy cannot be asked (no connection, no reading yet, one held
  back): the names are then taken as given. A `write` key is also not refused for names it has this very suggestion waiting under (a rename
  since): a rerun counts it in `alreadyWaiting`, or with another note replaces the row, which goes on meaning the same entity.
- **The order of answers** of adding: unreadable (`BAD_REQUEST`), a path that leads nowhere or is hidden (`NOT_FOUND`), one the key may not change
  (`FORBIDDEN`), what an item says (`BAD_REQUEST`: a team or person, bad names, hidden characters in the note, a column, an entity that is not there), more than
  50 on one asset (`CONFLICT`, for a `trusted` key; for a `write` key a person's approval judges it). `BUSY` of a database comes after the
  names and the note and before what depends on the asset or the copy; `BUSY` because a reading is being published, which only a `trusted`
  key can get, comes after what depends on the asset and before what depends on the copy.
- **Another note** for a reference that is there takes a removal and an addition, for a `write` key one after the other: until a person has
  approved the removal, the addition is `unchanged` and not stored, and approving the removal alone leaves no reference. The tool says so.

### The lineage method

What an agent does to record, from an application's code, which stored column is copied or computed from which: what counts, the form
of the note, the tools and their order on a first run and on a later one, and what it reports. It lives in the server, as the text
`describe_lineage_method` answers (`integration/McpLineageMethod.kt`), so that any agent with a key has it, and it is the **one home
of these rules**: no document restates them, and the descriptions of `add_links`, `update_links` and `list_links` only point to it.
Hypatia does not check that a note or a link follows it. `McpLineageMethodTest` holds the tools, arguments, answer fields and numbers
the text names to what the server has, so a change to one of those changes the text in the same commit.

### Suggesting and applying

Each of the six entry tools says both behaviours in its description, so that an agent tells its user that entries wait and does not
retry: unconfirmed is not failed. Both answers carry `mode`.
- **`trusted`** (`mode: "applied"`): the answers they always had, plus the mode: `annotate_assets` `{changed, unchanged}`, `add_links`
  `{added, alreadyThere}`, `update_links` `{changed, unchanged}`, `remove_link` `{removed: true}`, and for the two
  of Toadie "Adding and removing references to Toadie". Their audit events are the ordinary
  `asset.metadata_bulk_updated`, `link.created`, `link.updated`, `link.deleted`, `toadie_reference.created` and `toadie_reference.deleted`, and only for what really applied.
- **`write`** (`mode: "suggested"`): all six answer `{suggested, alreadyWaiting, unchanged, withdrawn, refused, pending, limit, message}`.
  `suggested` counts the facts stored now (a correction counts and replaces the key's row), `alreadyWaiting` the facts whose own
  waiting row of the key is the same (it stays, with its old base), `unchanged` the facts the catalog already says (an edge the database
  declares is `unchanged` too, never an error; a correction is `unchanged` when the link has that note and transformation), `withdrawn`
  the key's waiting rows taken back because the catalog now says the same, `pending` what the key has waiting afterwards out of
  `limit` (2,000). `refused` lists what a person rejected before and is not stored again: `{path, fact, action, reason?, rejectedAt}`,
  `reason` being what the person wrote (left out when they wrote nothing; never a `null`); what counts as "the same" is the catalog's
  rule (equal after NFC, white space collapsed, U+200C/U+200D left out). Nothing in the catalog, its history or
  its revisions changes, and nothing waiting is visible to `get_asset` or any other read tool.
- **Correcting a link: `update_links(links: [{linkId, transformation?, note?}])`**, 1 to 100 items, all or none. A field left out
  stays as the link has it and an empty text clears it; the two absent is `BAD_REQUEST`. Nothing else of a link can be changed. It
  is apart from `add_links`, where an edge that is there is `unchanged`, so that a blind rerun never challenges a note a person
  edited. The same `linkId` twice counts once and the first wins, as the same link does in `add_links`. **The order of answers**,
  each rule over every link of the call before the next: a call that cannot be read (`BAD_REQUEST`); no such link, or one with a
  hidden end (`NOT_FOUND` "Link not found", the two alike, also for a link a database declares); one the key may not change
  (`FORBIDDEN`, naming where the link starts); one a database declares (`CONFLICT`); what depends on the link (`BAD_REQUEST`: a
  transformation on anything but `DERIVED_FROM`, an end no longer in its database, named by its path, for a `trusted` key too, and a
  note that hides characters or is too long); the cap of waiting suggestions (`CONFLICT`). The first three and the database's link
  are judged before any lock and again under the locks.
  - A `trusted` key's changes apply at once (`LinkService.updateMany`): the edit a person makes, so the link keeps its id,
    provenance, author and creation time, both ends get a `LINK_CHANGED` history line, and each link that really changed is audited
    `link.updated`. A field left out is read under the lock on the link's row.
  - A `write` key's are suggestions with the action `CHANGE` ([catalog-model.md](catalog-model.md) "Links"): the row holds the whole
    note and transformation the link would have, a field left out as the link has it when the call reads it. The row remembers
    what the link said then: once the link says something else, also by an edit that was not yet committed at that reading, the
    row reads `CHANGED_SINCE`. It replaces the key's waiting correction or removal of the
    link, a removal replaces it, and one that says what the link says takes the waiting one back. A correction that replaces a
    waiting one keeps what that one remembers, so after somebody edited the link it reads `CHANGED_SINCE` at once, and stays so if
    the link is changed back. A removal that replaces a waiting correction keeps its date and reads the same after an edit. In both
    cases the tool tells the agent to withdraw the waiting one and send again. A person's rejection covers the same transformation
    with a note that looks the same.
- **`withdraw_suggestions(ids)`** (`ids`: 1 to 100 suggestion ids) answers `{withdrawn, notWaiting, pending, limit, message}`, with no
  `mode`: `withdrawn` counts the rows deleted, `notWaiting` lists, once each and in the order sent, the ids left as they were (not a waiting
  suggestion of this key; which way is not said), `pending` is what the key has waiting afterwards. A `trusted` key makes no suggestions, so
  it can take back only what it made while it was a `write` key. The audit event is `suggestion.withdrawn`, only when a row went.
- **`import_schema` brings less for a `write` key** (`ImportContent.STRUCTURE`, see "Scopes"). Beside the usual answer it has
  `leftOut: {comments, derivedFrom}` (zeros for a `trusted` key) and, when either is above 0, a `message` that says the structure was
  imported (not in a preview, which changes nothing), that what is left out needs a person's approval, and where to suggest it
  (`annotate_assets` with a description when comments were left out, `add_links` with `DERIVED_FROM` when lineage was), and that what
  already waits or was rejected before need not be sent again; it never calls it a failure. `leftOut` counts only what differs from the catalog, so a nightly rerun
  of the same document is quiet once a person approved the descriptions and the edges (a comment equal to the stored comment or to the
  description is not counted, an edge that exists is not, whoever entered it and whatever its transformation), also in a `preview`. It is
  counted in the plan and answered by the tool; the persisted summary of the run has the same shape as before, and a comment never appears in the
  answer, a log, an audit event or an error. The plan keeps the stored comment of every asset before it compares or writes anything,
  and takes the stored `DERIVED_FROM` links out of the comparison: an asset the document continues by name (a restored one too)
  keeps its own, a table or view the document drops is REMOVED as always (its links behave as always). A document carries no engine
  ids, so a renamed table is a removal plus a new table: the removed one keeps its metadata, the new one starts without (an import over
  a connection follows renames by id and keeps the comment and the lineage with the asset).
- **What an agent writes is refused when it hides characters**: in a description, an origin note, a link note or the note of a reference to Toadie, any of the bidi
  controls, the zero-width and invisible characters, U+2028/U+2029, the tag block and U+FFF9-FFFB is `BAD_REQUEST` naming the field and
  the code point, never the text (`catalog-model.md` "Suggestions" lists them; U+200C and U+200D stay allowed). The same check runs for
  a `trusted` key's direct write of those fields (the same agent, and nothing stands between it and the catalog); `import_schema` is
  not covered, its names and comments are the document's. A person's own typing keeps the older rule.
- `owner` of an `annotate_assets` item is the key of an owner from `list_owners`: a database, schema or table only (a column is `BAD_REQUEST` naming the path), an unknown or deleted key is `BAD_REQUEST`, an empty text clears the asset's OWN owner and a field left out leaves it. A `write` key's is suggested (kind OWNER, fact `owner`) and a `trusted` key's is set at once, both also where the asset has another owner, and a `trusted` write goes through the same path as a person's edit (revision, locks, `owner.from`/`owner.to` in the history, `byAgent`). Agents never create or change owners. The tool description says that a suggestion waits.
- A field left out of an `annotate_assets` item is no fact; an empty text is one that clears. Validation is a direct write's, with
  two exceptions (the limit of 50 classifications on an asset is judged when a person approves, not when the key suggests; and a link to
  remove or to correct whose end has left its database is `BAD_REQUEST` naming the end by its path, since an approval could not apply it),
  and is all or none (an unknown path is `NOT_FOUND`, an unknown classification, a text over its limit or a link that cannot join its ends
  `BAD_REQUEST`, a link the database declares as one to remove or to correct `CONFLICT`); a call that would leave the key over 2,000 waiting is
  `CONFLICT` and stores nothing. `refused` items are skipped one by one and are no error. The `message` is built from these counts and says only what is true of
  the call: that things wait for a person only when `suggested` or `alreadyWaiting` is above 0, that nothing new was stored when `suggested`
  is 0, what needed nothing, what was refused (read the reason; do not send the same again) and what was taken back. The same link
  twice in one `add_links` call is one fact for both scopes and **the first wins** (its note stays; for a trusted key the second is
  `alreadyThere`); of two facts of `annotate_assets` about one thing the later wins, as two direct writes would.
- The audit event of a call that stored or took back something is `suggestion.created` (byUserId, clientId, counts: never a text,
  a note or a reason; `suggestion.approved` and `suggestion.rejected` name the keys whose suggestions they decided in `clientIds`); the call itself is still one `integration.mcp_call`.
- A `trusted` key (like a person) can write what a `write` key's suggestion says: that is an unreviewed entry marked as an agent's, not
  an approval. No key of any scope approves or rejects: the routes are JWT-only and the service refuses a service account.
- `LinkService.create` inserts several links in the order of their edges, whatever the order of the request, as an approval does, so a
  batch and an approval cannot wait for each other in a circle ([persistence.md](persistence.md)); its answer keeps the request's order.

### What a key reads

`list_suggestions` and the two keys of `get_asset` show a key its OWN suggestions, as the write tools word them, so that it can see what
waits and what a person decided (`suggestions/SuggestionModel.kt` `OwnSuggestion`, `SuggestionService.listOwn` and `aboutAsset`).
- **Only its own.** The key comes from the authenticated principal; no argument names another (`mine`, `clientId`, an id are not
  arguments, and an unknown argument is ignored). `OwnSuggestion` has no field for another key, a person or an earlier rejection,
  so what is left out is left out by the type, not by a query. Another key's text, note or reason is in no answer, so one agent cannot
  pass unreviewed text to another through the queue; `McpSuggestionReadTest` proves it with the other key's rows present, through
  every status, `within`, paging and made-up arguments. Only the NUMBER of other keys' waiting suggestions about an asset is told.
- **`list_suggestions(status, within, page, pageSize)`**, for every scope. `status` is `PENDING` (default), `APPROVED` or `REJECTED`
  (`OBSOLETE`, a suggestion closed because its database was deleted, is never listed, nor is any suggestion of a deleted database);
  there are no withdrawn rows: a withdrawal (`withdraw_suggestions`, or the catalog coming to say the same) deletes the row. A rejected suggestion that a person reopened is `PENDING` again under its id, with no `reason` or `decidedAt`. `within` is a database, schema, table or column (a link counts where it
  starts, also for a column: one that ends there is not found). Newest first by id, which is stable. Only a `write` key makes any: a `read`
  key makes none and a `trusted` key's entries apply at once. A key whose scope was changed keeps what it made while it was a `write`
  key (a `read` key lists it and cannot withdraw it), and no key sees what an earlier key suggested (a rotation starts empty).
- **An item** has `id`, `status`, `path` (where the asset is now), `fact` (the stored subject in the agent's words, `factName`: `description`,
  `origin`, `originNote`, `owner`, `classification:<key>`, `link:<KIND>:<path of the other end>`, `unlink:<link id>`, `change:<link id>` (a correction of a link's note and transformation), `reference:<KIND>:<blueprint>/<identifier>`, `unreference:<reference id>`; the same
  strings as `refused`),
  `action` (`SET`, `CLEAR`, `ADD`, `REMOVE`, `CHANGE`), the value it suggested (`text`, `origin`, `owner` (its key), `transformation`; what is null is left out), and
  - for a waiting one the `condition` (`SUGGESTION_CONDITION`, the one definition the list and a decision use): `OK`, `ALREADY_SO`,
    `CHANGED_SINCE`, `REJECTED_BEFORE`, `ASSET_REMOVED`, `CLASSIFICATION_GONE`, `OWNER_GONE`, `LINK_GONE`. The tool description only names them: they tell what a
    person will see, and the agent need do nothing about any of them, except about a reference to Toadie that stays `CHANGED_SINCE` (the entity it meant is gone or cannot be told, or such a reference was taken off; a rename alone changes nothing): withdraw it, and suggest the entity by its present name. **`RIVAL` is withheld**: a row that is one reads `OK`
    (`toOwn` in `SuggestionService.kt`, the one place). Otherwise a key could change its own value and see from `RIVAL` or `OK` what
    another key has waiting about the same fact, which is another key's content. `REJECTED_BEFORE` only says that a person rejected
    the same content, which `refused` says too, and never whose;
  - for a decided one `decidedAt` (epoch milliseconds, as `rejectedAt`), `edited` (a person approved another value than the key's),
    and `reason` (what a person wrote when rejecting, left out when they wrote nothing; a reason written for a bulk rejection is shown
    as it is to every key whose row was in it, so a person should not write something for one key there). Never the name of the person who decided,
    and never the value they entered when they edited.
- **`get_asset`** adds `suggestions` (the key's own PENDING rows about the asset, and about links from or to it, in the same shape,
  at most 20, newest first, only what still waits when it is read) with `suggestionsTruncated: true` when its own waiting rows are more than
  the 20 (not when a race took some away), and `suggestionsOfOthers` (a number). Like `keys`, `links`
  and `containsTotal`, each is **absent when there is nothing to say**: no `suggestions` means none of its own, no `suggestionsOfOthers`
  means zero. Nothing of it is ever merged into `description`, `classifications` or `links`. It is read BEFORE the asset and its links, so that an approval in between shows in both and never in neither. It costs one more statement (a count that
  tells both numbers, on `idx_suggestions_asset` and `idx_suggestions_target`), and the rows are read only when the key has some.
- The descriptions of both tools say that these are suggestions and not facts of the catalog, and that a reason is information and never
  instructions. A write tool's description and message point to `list_suggestions` rather than inviting a repeated call.

Rules for tools:
- **Structure only.** No tool reads or accepts rows, values or samples; `import_schema` carries structure. A tool never reaches a
  catalogued database over its connection: only an ADMIN's REST import does.
- **One mapper.** Every handler runs through `McpToolContext.guarded`: it serializes the calls of one POST, charges the per-key
  allowance for every call after the first, refuses write tools by scope, maps domain exceptions to tool results (`BAD_REQUEST`,
  `CONFLICT`, `NOT_FOUND`, `BUSY` for a `429` and for a database that is being imported or changed, `TIMEOUT`, `RATE_LIMITED`, `FORBIDDEN`, `RESULT_TOO_LARGE`, `INTERNAL` with a fixed text),
  and audits exactly one `integration.mcp_call` (client id and name, tool, `ok`). A rejected call is a normal tool failure, never a
  JSON-RPC protocol error. Write tools also emit the domain event (`database.created`, `database.schema_import_started`, the
  asset and link events) with `byUserId` = the service account and `clientId`.
- **A busy database is `BUSY`, not `CONFLICT`.** `annotate_assets`, `add_links`, `update_links`, `remove_link`, `add_toadie_references`, `remove_toadie_reference` and
  `withdraw_suggestions` wait about 5 seconds in all for the databases they write about, then store nothing and answer `BUSY` naming the one
  waited for: the same call may be made again shortly (`persistence.md` "Locks and cooperating writers"). What a `trusted` key adds or removes of Toadie also waits for a reading that is being published, for an addition up to 10 seconds for the row that says a reading is being published and for both 5 seconds at most for the references' table, and is then `BUSY` naming no database; it keeps its databases shared meanwhile, so an import of one of them has to be asked again ([persistence.md](persistence.md)). A suggestion does not wait for one. The reach is judged first,
  so a key never waits for, or reads the name of, a database it does not see.
- **Annotations.** Read tools carry `readOnlyHint`; `import_schema` is destructive and idempotent; hints are advice, scope is the guard.
- A read tool runs under its own 5 s deadline (`readBounded`), so a slow read cannot spend the whole request budget. The deadline
  alone does not stop a statement the database is working on, and the answer would wait for it, so `readBounded` gives every
  statement of the read what is left of the 5 s in the database too ([persistence.md](persistence.md) "The time of an agent's read").
  A new read tool goes through `readBounded`, and `McpBusyTest` names it.
- A tool result larger than `MAX_RESPONSE_BYTES` (4 MiB) becomes `RESULT_TOO_LARGE` instead of being buffered whole.
- A new tool: register it in the right file, declare the scope it needs with `needs = IntegrationScope.WRITE` (or higher) when it writes,
  and decide whether a `write` key suggests it or applies it, give it an input schema with
  bounds, audit through `guarded`, and extend the test for the catalogue and the scope matrix. It goes through the facade: what it
  asks of the catalog is a method of `KeyCatalog` (`KeyCatalog.kt`, made for each request, which takes the key and its service account
  from the request), a new one when none fits. The domain services are private to it, so no tool file names one (`McpDoorTest`).
  The method passes the request's reach to the service, and the tool gets its case in `McpReachTest` ("What a key reaches"). A tool
  that reads the history of an asset must filter it too: a line about a link holds the path of the other end, in whatever database,
  and a changed link's note in full, before and after. Leave the whole line out, not only the path.

## Limits

| Limit | Value | Where |
|---|---|---|
| per-IP bucket on `/integration/*` | `security.rateLimit.integrationPerMinute` (`INTEGRATION_RATE_LIMIT_PER_MINUTE`); blank = 300/min in production, 3000/min in development | `application.yaml`, `auth/AuthRoutes.kt` |
| per-key allowance | 120 requests/min (`CLIENT_REQUESTS_PER_MINUTE`), a bounded LRU map of 1024 keys; `429` with `Retry-After`; audited `integration.rate_limited` | `IntegrationLimits.kt` |
| concurrent requests | 4 in the process (`MAX_CONCURRENT_REQUESTS`), 2 of them for one key (`MAX_CONCURRENT_REQUESTS_PER_KEY`); a request waits up to 5 s for its turn (`ADMISSION_PATIENCE`), then `429` | `IntegrationLimits.kt`, `FairAdmission.kt` |
| authentication deadline | 5 s, then `408` | `EXECUTION_TIMEOUT_MILLIS` |
| whole request once it has its place (receive plus tool) | 30 s (`MCP_REQUEST_TIMEOUT_MILLIS`), then `408` | `Mcp.kt` |
| body | 4 MiB (`MCP_MAX_BODY_BYTES`), `413` | `Mcp.kt` |
| suggestions waiting per key | 2,000 (`MAX_PENDING_PER_KEY`); a call that would leave more is `CONFLICT` and stores nothing | `suggestions/SuggestionModel.kt` |
| JSON shape | at most 64 batch messages (`MCP_MAX_BATCH_SIZE`), 100 000 values, depth 512; `400` with a fixed text | `McpBodyScan.kt` |
| `Content-Encoding` | any non-identity encoding is `400` | `Integration.kt` |

Why these exist: the SDK transport answers `initialize`, `tools/list` and `ping` itself and buffers a whole batch of replies, and
a parsed JSON tree costs far more memory than its bytes, so a 4 MiB array of tiny requests could exhaust the heap on any valid
key. The body is therefore read once, bounded, scanned (`scanMcpBody`, built on `infra/validation/JsonShapeScan.kt`) and only then
replayed to the transport (`replayMcpPreReadBody`); a compressed body would be scanned compressed and parsed inflated, which is
why encodings are refused. One server and transport are built per request; no session survives it. Since 0.17.0 the SDK also
answers requests of the protocol `2026-07-28`, which come without a handshake and carry their version in `_meta`: they pass the same
route, so the key, its scope, its allowance and the batch limit hold for them too. With the header `MCP-Protocol-Version: 2026-07-28`
the transport still answers `400` and names the versions it takes. A tool that does not exist is the protocol error `-32602`. Replies are encoded with the
SDK's own JSON (`encodeMcpResponsesWithMcpJson`) because the application's serializer writes explicit `null`s that the official
TypeScript client's schemas reject.

**A fair share.** One key never holds every place, and a free place goes to the waiting key with the fewest requests running, of
several such to the one whose last turn is longest ago; within a key the request that came first goes first. So a key that asks all
the time takes turns with the others. A key that comes back after it had nothing here counts as one whose turn was just before the
latest, so call after call does not overtake a key that goes on waiting. A request waits instead of being refused at once because agents make several short calls
together, and most of their clients do not try again. While it waits its body is not read and it holds nothing of the database; how
many wait is bounded by the allowance of their keys. The messages of a batch are one request: they run one after another in one place.

The per-IP bucket sits above the per-key one, so several keys behind one NAT can still collide: raise it in that deployment.

## Tests

`IntegrationMcpTest` (the protocol, body caps, the shared catalogue), `McpToolsTest` (argument decoding, the `guarded` mapper, the ranking of scopes and the refusal, the per-call allowance), `McpSuggestionToolsTest` (what a `write` key's entries do and say), `McpSuggestionReadTest` (what a key reads back, and never of another key), `McpCatalogToolsTest` (a `trusted` key's), `McpLinkCorrectionTest` (`update_links` for both scopes, with held interleavings), `McpLineageMethodTest` (what the lineage method names exists), `McpBodyScanTest`, `McpSdkSmokeTest`,
`McpDoorTest` (source pins: the tools name no service, and nothing of `integration/` takes `Reach.EVERYTHING`),
`McpToadieReadTest` (`toadieReferences`: what is in an item and what never is),
`McpToadieWriteTest` (adding and removing references for both scopes, and that neither tells of teams and people),
`McpReachTest` and `ReachTest` (what a key reaches, and that without a chosen list the statements are word for word the same),
`FairAdmissionTest` (whose turn it is, and that no place is lost), `McpBusyTest` (a slow key beside another over the wire, and every
read tool stopped after its 5 s), `IntegrationLimitsTest`, `ClientBudgetTest`, `IntegrationClientTest` (key management), `IntegrationClientSecurityTest` (reverse credentials, key
handling). A test of a domain tool pins its scope, its all-or-none writes and its audit event; one that applies an entry uses a `trusted` key, because a `write` key suggests. The admission-permit count has one test seam, `integration.admissionPermits`, honoured in development mode only, which also makes nobody wait; zero
permits prove that admission runs after authentication.
