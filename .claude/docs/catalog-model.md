# The catalog model

What Hypatia stores about databases and the rules that keep it true. Tables: `V6__create_catalog.sql`. Code: `catalog/`, `connectors/`,
`sync/`.

## Assets

A catalogued **database** (`databases`: name, engine, description, optional connection) has a tree of **assets** in one table, `assets`:

```
DATABASE > SCHEMA > TABLE > COLUMN
```

All four levels carry the same metadata, history and classifications, which is why they share a table. A TABLE is anything with columns: a
table, view, materialized view, foreign or partitioned table, or a Redis key pattern (`session:{id}`, see "Imports"). An engine without schemas has one
named `default`; a Redis logical database is a schema (`db0`).

An asset's **state** is ACTIVE (in its database), REMOVED (an import no longer found it) or DELETED (its whole database was deleted from
the catalog; invisible everywhere). REMOVED assets keep all metadata, are hidden unless asked for, and become ACTIVE again when the
database has them again.

An asset is addressed by id in the API and by **path** for people and agents: `shop.sales.customers.email`. A name with a dot, a quote or
outer whitespace is written in double quotes (`catalog/AssetPath.kt`).

## Who writes what

| Written by imports only | Written by people and agents only |
|---|---|
| names, kinds, order of columns | description |
| data type, sizes, allowed values, nullability, default, generated | origin and origin note |
| comment in the database, row estimate | classifications |
| keys and indexes (`table_keys`) | links with provenance USER or AGENT |
| links with provenance DATABASE | owner of a database, schema or table (people; an agent only suggests one, and a `trusted` key's `annotate_assets` sets it at once) |
| references to entities of Toadie on a database, schema or table (people; an agent only suggests one, to add or to remove, and a `trusted` key does it at once; `get_asset` shows them and an agent's `run_query` may ask for them) |
| | that a result does not need a classification of its source (people only: no agent tool sets or shows it; "Results to check") |

The database's comment (`db_comment`) and the description are separate on purpose: the first follows the database, the second survives it.

Sizes make types comparable across engines: `byteLength` is exact for a fixed-size type and the most a limited text can take; it is null
when there is no limit. `connectors/TypeFacts.kt` derives them from the type's text when the engine's catalog does not say.

`allowedValues` are the values of an enumeration type: part of the type's definition, never read from rows. They come from the engine's
catalog or from a type text that lists them (`enum('a','b')`), as a JSON array in the declared order, cut after 500 values or 10,000
characters. A new order alone, and values first learned about an unchanged type, are stored without a line in the history.

## Links

A row of `asset_links` joins two tables or two columns, across databases if need be:

- `REFERENCES`: from the referring column to the one it refers to. Foreign keys arrive as one link per column pair, sharing the
  constraint's name.
- `DERIVED_FROM`: **from the copy or result to its source**, with an optional transformation (COPY, TRANSFORMED, AGGREGATED). A view
  brings one to each table it reads, and each of its columns one to every column its value is made of. PostgreSQL's are read from the
  query tree it stores (`PostgresViewColumns.kt`), MySQL's and MariaDB's from the text they write themselves (`MySqlViewColumns.kt`);
  ClickHouse keeps the text as it was typed, so its views have table-level ones only. A column that only filters, joins, groups or
  orders the rows, or stands on the right of an EXCEPT, is no source. A view that cannot be read, or that would go past
  `SchemaLimits.MAX_COLUMN_SOURCES`, brings no column-level links, and that is no error. The first ones of a view are something an
  import learned and not reported as a change.
- `DUPLICATES`: the same data kept twice. It has no direction; it is stored once, smaller id first.

Provenance says who claims it: DATABASE (only an import changes it), USER, AGENT. When a database starts declaring what a person had
entered, both stay, because the person's may carry a note. A link to a REMOVED asset is kept but inactive.

**Duplicate candidates** are computed, not stored: columns of different tables with the same folded name and type, not keys, not yet
linked. A column whose name or data type is longer than 600 bytes is never a candidate (the index behind the page cannot hold it; `persistence.md` "Search indexes (V21)"). A group is listed whole until each of its columns is linked to another one of it. Hypatia never compares values, so a candidate
stays a question until somebody links it.

**Lineage read** (`GET /api/v1/lineage`, `catalog/Lineage.kt`): the `DERIVED_FROM` links in force, told as the data flows, so the other
way round from how they are stored: `fromId` is the source (a link's `target`), `toId` the result (its `source`). A *flow* is one pair of
tables, with how many links join the two tables and how many their columns; a table whose own column feeds another is a flow with
`fromId == toId`, which adds no step and no count to the table. Without a focus it answers every table that takes part in a flow, those
with the most flows first; with `databaseId`, the tables of the flows that touch that database (and every flow between those). With
`focusId` (a table, or a column, which stands for its table) it walks `upstream` steps towards the sources and `downstream` towards the
results, each 0 to 10, 3 by default, each side in its own direction only, the nearest tables first; `databaseId` is then ignored.
With a focus, `upstreamOfId` and `downstreamOfId` (repeated, at most `MAX_LINEAGE_OPENED` values each) name tables that go one step
further on their own, whichever side of the focus they are on: what each is derived from, or what it feeds. What is found so counts one
step past the named table and can be named as well; the flows stay every flow among the answered tables. What the steps find comes first,
in the order it has when nothing is named, and what comes only through named tables after it, the nearest first, so the bound leaves out
that first; a table found both ways counts as the steps'. The id of a table that is not found changes nothing. A table found but
left out by the bound still counts what it brings in `total`, and only there: that comes after the table itself, so it is left out too,
and the kept tables stay joined to the focus.
The counts of a table (other tables it is derived from and feeds) and of a column (columns) are of the whole catalog, not of the answer.
Bounded: 500 tables (`total`, `truncated`), 2,000 flows, 5,000 links with their facts. Links come pair by pair, those of the focus
first, so whole pairs come first and the last one kept may be partial (then `linksTruncated`). Left out: the other link kinds, inactive links, links into a damaged database, notes (`GET /api/v1/links/{id}`) and
everything that only waits as a suggestion. What it costs, and how many are read at once before a request waits and is then
refused (`429`), is in `persistence.md` "A damaged row".

The answer also says, about its tables and listed columns and as confirmed only, who answers for them and how they are classified.
`owners`: each owner in effect ("Owners") with its tables (a table under none is in no
entry). `classifications`: each with what carries it, in the order of the registry. A table *carries* one when it has it itself or
through its schema or database, not when only some of its columns have it. A column is in `columnIds` only for its own mark; it also
carries whatever its table does, so what it has from above is read from its table. Each classification also has `toCheck`, its results to
check among the links of the answer (`toCheck`) and those a person has decided about (`exempt`, "Results to check" below), each by
`fromId` and then `toId`. At most 20,000 marks are read (`MAX_LINEAGE_MARKS`), and at most 20,000 results to check or decided about, one
for each classification and pair of columns (`MAX_LINEAGE_CHECKS`); above either no classification is listed and
`classificationsTruncated` says so, because part of them would show a marked column as unmarked or leave a result to check unsaid. The
second number is its own because a few classifications on one database reach every link of a picture. The marks and the results to
check are two statements, each with its own snapshot: the second asks about the classifications that the first listed and no other.
The paths read says of its steps only what is to check ("Results to check").

**Paths** (`GET /api/v1/lineage/paths`, `catalog/LineagePaths.kt`, the search in `LineagePathSearch.kt`): the same links as a list, each path
from a source of the data to a result. Two levels that never mix inside one path: at `TABLE` a node is a table and a step is a flow between
two different tables, through links of either level (a flow inside one table is no step); at `COLUMN` a node is a column and a step is a
link between two columns (a link between two tables says nothing of columns). A column asked for at `TABLE` stands for its table, a table
asked for at `COLUMN` for all of its columns. A node **starts** a flow when no link leads into its strongly connected component and
**ends** one when none leads out, so tables that feed each other in a circle start or end a flow together. A **row** is a pair of ends: the
shortest path between them (ties go to the lower id) and `ways`, how many paths of at most 10 steps that hold no node twice join them.
Without an end: every start with every end it reaches (with `databaseId`, over the flows that touch that database); with `fromId` or
`toId`: everything it reaches or everything that reaches it; with both: every way as a row of its own, the shortest first. Then
`databaseId` is ignored. A path stops at the tenth step. Flags: `moreUpstream` / `moreDownstream` say that the flow does not start or end
where the path does (the catalog-wide counts are above those of what was read, or the tenth step was not the end; never for an end that
was asked for), `waysCut` that the count stopped early, `truncated` that not every path is listed. Bounded by `LineagePathLimits`: 500
rows, 50,000 pairs read by one search, half from each end when both are chosen (more and an overview lists nothing, as half a graph would show wrong starts; a walk from an end
stops a level early), 2,000,000 links followed for the rows and as many again for their ways (200,000 for the rows of one start), two
searches at once (`429`). What is to check under its steps is read afterwards ("Results to check"). A walk reads no links out of its tenth step, so a circle that closes only there is seen as going on. The loader reads pairs with their facts and lets the search run outside any transaction. A step says what
happens (`transformations`, `unstated`) and who says so (`provenances`), never a note or an author.

## Classifications

A classification has a key (what queries and agents use), a name, a category (confidentiality, regulation, other) and a colour. They are
managed by administrators; `V7` seeds the usual ones.

An asset **effectively** carries its own classifications and those of everything above it; a table also shows what its columns carry. The
filters and the query language use the effective set, so classifying a schema `gdpr-personal` covers every column in it. Only the asset's
own ones are stored.

## Results to check

A column made from data that carries a classification may need it too. For a classification, a pair of columns (a source and a result,
as the data flows) joined by `DERIVED_FROM` links in force is **to check** when all of these hold:

- the **source** carries it in effect: on the column, its table, its schema or its database;
- the **result** does not carry it in effect, at any of those four places;
- at least one of the links of the pair is not `AGGREGATED`. A link that states no transformation (or a damaged one) is checked.

Only links between two columns are judged, also where both columns are in one table; a link between two tables says nothing of columns.
It is one step at a time: a result that is not marked passes nothing on. Only confirmed marks count, on either side: one that waits as
a suggestion neither settles a result nor asks for one. Whether a pair is to check is not stored: marking the result settles it, and so
does a person's decision that the result does not need the classification.

**Does not need** (`catalog/LineageExemptions.kt`, table `lineage_exemptions`, V24; `POST`, `GET` and `DELETE
/api/v1/lineage/exemptions`). Any signed-in person may say, of one pair to check and one classification, that the result does not need
it, with a reason if they like (`note`, at most 2,000 characters), and any signed-in person may take that back. No integration key can:
it silences a warning, which is a person's judgement. It is metadata of the result: made under the share locks of both databases and taken back under that of the result's, with
`EXEMPTION_ADDED` or `EXEMPTION_REMOVED` (the classification by key, the source column) in the result's history, and without touching
its revision. The **note is on the row alone**: in no history line, audit event, log or agent's answer. `409` when the pair is not to
check for the classification, or is decided about already. A read lists a decided pair as `exempt`, not as `toCheck`.

A decision is keyed on the **source column, the result column and the classification**, not on a link:

| What happens | The decision |
|---|---|
| Another source of the result, or a source marked later with another classification | is another pair, which is to check |
| The link's transformation changes, or the link is removed and added again | stays |
| No link in force is left, or all that are left are `AGGREGATED` | says nothing until that changes (`NO_FLOW`) |
| The result is marked, on the column or above it | stays and says nothing (`RESULT_MARKED`); it speaks again if the mark goes |
| The source no longer carries the classification | says nothing (`SOURCE_UNMARKED`); it speaks again if the mark is back |
| A column is REMOVED by an import | says nothing (`COLUMN_REMOVED`; its links are inactive); it speaks again when the column is back |
| A column is renamed, or taken over by an import | follows it: the id is the same |
| The result's database is deleted | is deleted with it |
| The source's database is deleted | is deleted with it, with an `EXEMPTION_REMOVED` line in the result's history (those left from before V38 went without one) |
| The classification is deleted | is deleted with it, without a history line: nothing carries it, so it says nothing |

**The list** (`GET /api/v1/lineage/checks`) is the same rule over the whole catalog, for any signed-in person and no key: with `state`
`TO_CHECK` the pairs to check, with `EXEMPT` those decided about, with `SILENT` the decisions that say nothing now, each decision with
its note, who decided and when. **Every decision that can be told is in exactly one of `EXEMPT` and `SILENT`**: the silent ones are the
decisions that the rule does not find as decided (`catalog/LineageSilentDecisions.kt`), so the rule is still said once. A silent row says
why in `silentBecause`, the first of `COLUMN_REMOVED`, `NO_FLOW`, `RESULT_MARKED` and `SOURCE_UNMARKED` that holds, worked out for the
rows of a page alone; it explains and decides nothing, and a change of the rule has to be followed there. Clearing a silent decision is
taking it back: the same request, history line and audit event, with `onlySilent=true`, so that a decision that has come to apply again
since the person saw it is not lost: it is judged by the rule once more, under the locks of deciding, and is `409`
`lineage-decision-applies` and stays. One that is silent for another reason by then is cleared, and one that is gone is `404`. Without
the parameter a decision is taken back whatever it says. Neither list holds a decision about anything in a damaged database or of
a damaged classification. The list is paged, narrowed by
`classification` and by the result's `databaseId`, and ordered by classification (the registry's order), result path and source. At most
two reads run at once (`429`) and each statement has 5 s: past that the answer is a `400` that asks for a narrower question, which a
catalog of millions of column links can reach (`persistence.md` has the figures).

**On the page of a column** (`GET /api/v1/assets/{id}/lineage-checks`, any signed-in person and no key): the same rule for one column
at one end of its flows, said by `as`: as a **result** (`RESULT`, the default), what it is to check for itself; as a **source**
(`SOURCE`), the results that are to check because of it, so those of the flows that start at this column, wherever it has the
classification from (itself, its table, its schema or its database). Anything else, or the parameter twice, is `400`. A row is to
check, decided (with its note, who and when) or a decision that says nothing now (`silentBecause`, as on the list); what the list
leaves out is left out here too, a decision about a result in a damaged database included. Ordered by classification (the
registry's order), then by the path of the column at the other end (the source, or for `SOURCE` the result), then its id; empty for
anything but a column. At most 200 rows (`MAX_ASSET_LINEAGE_CHECKS`), the rule's kept before the silent ones, and `truncated` says
that there are more; past the cap, which of them are kept is in no promised order. It takes neither of the list's two places and sets
nothing for its transaction: it starts from the links and the decisions of one column, so a column's page is never refused for what
others read (`LineageCheckTest` pins that the rule reads no table of the links, the marks or the decisions whole, at either end).

**The paths** (`GET /api/v1/lineage/paths`) say it of their steps: `toCheck` of a step holds the classifications for which it is to
check, and `classifications` of the answer names them, in the registry's order. A step of columns is a pair; a step of tables is to
check when any pair of columns from the one table to the other is (a step that only a link between the tables is behind never is). A
pair decided about is not to check, and the paths do not say that it was decided. Only the steps of the listed paths are judged, over
every link between their ends, after the paths are found and in a transaction of its own: with more than 20,000 findings (one for each
classification and step, `MAX_LINEAGE_CHECKS`), or when the read fails or a statement takes more than 5 s, the paths are answered as
they are, no step says anything and `checksLeftOut` says so. That is not "nothing to check". The screen can narrow the listed paths
to those with something to check (`.claude/docs/web/lineage.md` "Paths"); the search knows nothing of that.

The rule is said once, on the server, in SQL (`lineageCheckRule`, `catalog/LineageChecks.kt`); the screen draws the pairs that a read
lists and decides nothing. The lineage read judges the links its answer holds, so a pair whose other links were cut by the bound of 5,000
is judged by those that are left. `LineageCheckTest` holds the rule as ten lines over an answer and compares every answer with it.

## Owners

An owner is a team that answers for a database, schema or table: a key (as a classification's), a name, a contact (one line, a mailbox or a
channel) and a description. Administrators keep the list (`/api/v1/owners`, at most 500). It informs and never limits who may edit. An owner in
use cannot be deleted (`409`); `assetCount` is the assets that are not `DELETED` whose own `owner_id` it is.

A database, schema or table has at most one owner of its own (`assets.owner_id`); a column has none (`400`, and a CHECK behind it). Anybody
who may edit metadata sets it with `ownerId` of the metadata `PUT`, under the asset's revision, and the history line says `owner.from` and
`owner.to` as the owners' keys. An asset **shows** three: `owner`, its own; `toadieOwner`, the one Toadie gives it itself (below), with the
`team` it comes through (`identifier`, `title`); and `inheritedOwner`, the nearest one above it (table, then schema, then database) whether
or not it has its own, with the asset it is on (`from`) and its `source` (`HAND` or `TOADIE`; hand-set first where one asset has both). In
effect is `owner`, else `toadieOwner`, else `inheritedOwner` (`effectiveOwner` in `Assets.kt`): unlike classifications, owners do not add
up, the nearest replaces. All are read in one statement for a page of assets (`ownersOf` in `AssetReads.kt`). An
import never touches `owner_id`, and an asset that is REMOVED keeps it. An agent may name an owner in `annotate_assets` (`owner`, the key of one in `list_owners`; an empty text takes the asset's OWN owner away, left out leaves it; a column is a `400` that names the path, an unknown or deleted key a `400`): a `write` key only suggests it (kind OWNER, in "Suggestions" below), a `trusted` key sets it at once through the same `changeMetadata` as a person's edit (revision, history `owner.from`/`owner.to`), both also where the asset already has another owner. An agent never creates, changes or deletes an owner. An agent reads the keys ([integration-api.md](integration-api.md) "Owners in an
answer") and has `list_owners` for the rest. Code: `catalog/Owners.kt`, `OwnerService.kt`,
`OwnerRoutes.kt`; the write is in `MetadataWrites.kt`.

**A team of Toadie.** An administrator may tie an owner to one `_team` entity of Hypatia's copy of Toadie (`PUT` and `DELETE
/api/v1/owners/{id}/toadie-team`; the `PUT` names it by its `identifier`, exactly as written). The tie holds the entity's id, so a renamed
team is still that team, and one team is one owner's (`409`, with the other owner in `instance`); a deleted owner holds none. Nothing is tied while Toadie is not read,
before it was first read, or while a reading is held back (`409`): the copy is then not what a person sees in Toadie. Untying needs none of
that. A tied owner cannot be deleted (`409`; untie it first). An owner says its team in `toadieTeam`: the `identifier` and `title` Hypatia
last knew (empty where it has none), `CURRENT` or `GONE`, and `goneSince`; also where Toadie is no longer read. A tie may be **set aside**
(the team it meant with its identifier and title, as a reference's), which reads as `GONE` and keeps no other owner from that team. A tied
owner takes the team's title as its **name**, where it can (`toadieTeam.nameFollows`), and its `PUT` keeps the name until it is untied
(`persistence.md` "Toadie copy"). Two tied owners whose teams swapped their titles therefore both keep their names, with `nameFollows` false: untie one, rename it and tie it again, and both settle at the next reading. No key sees anything of a tie but that name and, as `toadieOwner`, which owner it gives an asset.

**The owner a team gives.** Toadie also gives owners, **worked out when read and never stored**: nothing writes `owner_id`, so there is no
history line, no revision and no lock. An asset takes one when its own `SAME` references whose entity is still in Toadie point at entities
that name **exactly one team** between them (an entity without a team adds nothing), the `_team` entity of that identifier, spelled
exactly, is still there (the lowest id of two, as for a tie), an owner that is not deleted is tied to it, and the connection to Toadie is
on. Only its own references: each level is judged by itself, and a hand-set owner comes before Toadie's at the same level. So a reference
removed, an owner untied, an entity or team gone from Toadie, a tie set aside or the connection switched off takes the owner away at
once, and it returns with its cause. A REMOVED asset keeps its references and so this owner; a `USED_BY` reference and a waiting
suggestion give none, and a column has none of its own. What an edit writes, `ownOwner`, `assetCount` and OWNER suggestions stay about the
hand-set owner. The one definition is `catalog/ToadieOwners.kt`.

**Finding by owner** judges the owner in effect, in one definition, `ownerInEffect` in `AssetFilter.kt` (the id of the nearest owner:
the asset's own, else the one Toadie gives it, else the same two of its table, then of its schema, then of its database): the list and graph filters `owner` (keys, any of them, at most 50) and `unowned` (both: nothing
matches; a key no owner has matches nothing), the overview's `ownedTables` (active tables with one), the graph node's `owner` and the query
properties `owner`, `ownOwner` (hand-set, on the asset itself) and `toadieOwner` (what Toadie gives the asset itself, also where it has one
of its own). The filters ask for the ids of the databases, schemas and tables whose owner in effect matches and
then for `COALESCE(a.table_id, a.id)` among them, so that a column is found through its table; the subquery does not depend on the row.
Over the whole catalog it is made a hashed set (`IN (…) IS TRUE`, `asHashedSet`): as a join, a prepared statement's generic plan asks
the owner of every column in a nested loop, 1.3 s for 500,000 of them instead of 0.27 s. A list narrowed to a database, a schema or a
table keeps the join, which asks only that part. `unowned` is a `NOT EXISTS` of its own, not a negated `IN`, so that it stays a join
once most tables have an owner. The overview asks each table's own row and joins nothing. What Toadie gives is read once for a
statement, into an object each asset is looked up in (`toadieOwnerOf`), a `WITH` query that `SqlText` puts at the head of every
statement that names it (`TOADIE_OWNER_MAP`), and compiling is off on the pool (`.claude/docs/persistence.md` "No compiling (`jit`)").

Measured through the API on PostgreSQL 18 with 100,000 tables, 500,000 columns and 400 owners, the median of seven runs after a
warm-up, a developer's machine with 18 cores at a load of 6 to 14. A list is a count and a page. "Before" is the build without Toadie's
owners, compiling on as it was; "never" is Toadie never connected; "connected" has 5,000 `SAME` references, each with a team that an
owner is tied to.

| Request | Before | Never | Connected |
|---|---|---|---|
| Tables, `owner=` | 300 ms | 210 ms | 200 ms |
| Tables, `unowned` | 380 ms | 200 ms | 140 ms |
| Columns, `owner=` | 380 ms | 270 ms | 270 ms |
| Columns, `unowned` | 1020 ms | 900 ms | 560 ms |
| Overview | 290 ms | 150 ms | 140 ms |
| Graph of one database, `owner=` | 20 ms | 20 ms | 30 ms |
| Graph of one database, `unowned` | 70 ms | 40 ms | 30 ms |
| Query, `t.owner =` | 1030 ms | 120 ms | 130 ms |
| Query, `t.toadieOwner =` | (new) | 20 ms | 50 ms |
| Query, `c.owner =` | 4220 ms | 760 ms | 810 ms |

`unowned` on columns counts and sorts every column it finds, and a query over `c.owner` asks the owner of each column: both take up
to a second at this size, with Toadie's owners or without.

A query may ask for an owner as often as its text has room for, over a hundred times, and that is why the object is built once. With
one built for each place, 20 mentions of `d.owner` took 0.9 s and 290 MB in the backend, and 130 ran out of the 5 s budget at 1.5 GB.
Built once, 1, 20 and 130 mentions take 12, 12 and 24 ms and 33, 53 and 170 MB (peak resident memory of the backend, the statement
alone, 5,000 references). Each place still holds a copy of the object until the statement ends, so this grows with the references:
with 20,000 of them 51, 93 and 340 MB, the statements 50 to 80 ms.

A bulk edit sets `ownerId` or `clearOwner` (both is `400`) on the assets it lists.

## Owners to decide

An asset with an owner set by hand, to which a team of Toadie gives **another** one on that same asset ("The owner a team gives"
above), is a **question** for a person. It never changes the owner in effect: the hand-set one counts until it is taken away. The same
owner on both sides is no question, nor is a hand-set owner on one level and Toadie's on another, and a column has none. A REMOVED asset
keeps its question, as it keeps both owners. The one definition is `ownerQuestionsAmong` in `catalog/OwnerQuestions.kt`.

Any signed-in person answers it (`POST /api/v1/assets/{id}/owner-question/keep` and `…/follow`), naming the two owners they saw
(`ownerId`, `toadieOwnerId`). The answer is judged against what is there under its locks, not against the asset's revision, which moves
for a description edit and stands still when Toadie changes: another pair, no question, or (for `keep`) a pair that is kept already is
`409` `urn:hypatia:owner-question-changed` and changes nothing.

- **Keep** stores the pair (`asset_owner_keeps`, one row per asset, V31). The asset's metadata and revision stay; its history says
  `OWNER_KEPT` with `owner` and `toadieOwner`, both owners' keys.
- **Follow Toadie** is an ordinary metadata edit that takes the hand-set owner away (`changeMetadata`): the revision moves, and the
  history line says `owner.from` and `followedToadie`, the key of the owner Toadie gave. It is also allowed on a kept pair, which is how a
  Keep is taken back.

A Keep speaks only while the hand-set owner and the one Toadie gives are exactly the two it names.

| What happens | The stored Keep |
|---|---|
| The hand-set owner changes or is cleared, by anyone (edit, bulk, `trusted` key, approved suggestion, Follow) | deleted in that transaction: changed and changed back asks again |
| Toadie gives another owner (the team changed, the tie moved) | stays and says nothing; the new pair is an open question, and a new Keep replaces the row |
| Toadie returns to the stored owner with no answer in between | speaks again, no new question (nothing on Toadie's side writes, so nothing could delete it) |
| Toadie gives no owner: the owner untied, the reference removed, the entity gone, several teams, the connection off, the tie set aside | stays and says nothing; speaks again when the pair returns |
| The owner Toadie gave is deleted (only once it is untied) | deleted with it, no history line |
| The hand-set owner is deleted | cannot happen: `409` while an asset has it |
| The team is renamed in Toadie | nothing: the tie is by the entity's id |
| The database is deleted | deleted with it |

`GET /api/v1/owner-questions` lists the assets with an open question, or with `state=KEPT` those with a kept one
([list-endpoints.md](list-endpoints.md)). Every read of an asset says its question as `ownerQuestion` (`state`,
`keptAt`, `keptByName`; `null` where there is none): `ownersOf` reads it in the one statement that reads the owners, so the pair a person
sees and the question are of one moment. The query language cannot ask for it, and the graph, `GET /api/v1/overview` and the integration
keys say nothing of a question or a Keep. The menu and the overview page say how many wait: the total of the list, where Toadie is
read.

## Suggestions

An agent whose entries need approval does not change the catalog: it **suggests**, and a person decides (approves or rejects). Whose entries need approval is the key's scope: a `write` key's `annotate_assets` (descriptions, origins, classifications and owners), `add_links`, `update_links`, `remove_link`, `add_toadie_references` and `remove_toadie_reference` suggest, a `trusted` key's apply at once, and `import_schema` applies at once for both, with less for a `write` key (below, and `integration-api.md` "Suggesting and applying"). A suggestion
(`suggestions`, `V11`; code in `suggestions/`) is ONE proposed fact about ONE asset: a description, an origin, an origin note, an owner (of a database, schema or table), one
classification added or removed, one reference to Toadie added or removed (of a database, schema or table), or one link added, removed or corrected (about its source). It is not metadata, and nothing that reads metadata reads the table (lists,
filters, effective classifications, the query language, the graph, the lineage read, the paths read, the overview, duplicate candidates), so an unconfirmed fact never
looks confirmed. There are TWO exceptions, both for people and neither for a key: the lists of tables and columns can be told
which rows have something waiting, and how many, and are never told what (below, "Waiting suggestions in the lists"); and the graph can draw, behind a switch, the lines that waiting link suggestions make between the nodes on screen (below, "Suggested links on the graph"), told where they run, of what kind, add or remove, and how many, never what. `SuggestionSeparationTest` keeps the table out of all other code (part 1, source patterns) and asks every surface that shows the
confirmed catalog (asset list, detail, query language, graph, lineage, paths, overview, duplicate candidates, `search_assets`, `get_asset`) before and
after a person approves (part 2, behaviour). A suggestion leaves no history and does not change the asset's revision.

**Waiting suggestions in the lists** (`suggestions/SuggestionCounts.kt`). The Tables and Columns lists show a badge "n suggested" on a row
with waiting (`PENDING`) suggestions, and `GET /api/v1/assets` takes `hasWaitingSuggestions` (`true` has some, `false` has none; tables and
columns only, `400` for another `kind`). Both read one definition, `waitingEnds`, built on the conditions of the suggestions list
(`SuggestionFilter().conditions(Reach.EVERYTHING)`: status PENDING, no DELETED asset, no damaged database or row), so that the number equals the `total` of the
Suggestions list the badge leads to: for a table the suggestions about it and its columns (`tableId`), for a column those about it and the
links that end at it (`assetId`), a link counted once for each end it touches; a column's number is therefore not the sum of anything. The
counts (`GET /api/v1/suggestions/counts?assetId=1&assetId=2…`, one to 100 ids, repeated ids once) answer in ONE statement, with an entry for
every id that is a table or a column (0 when nothing waits, REMOVED ones too) and none for any other id: unknown, DELETED, a schema, a
database. The filter is a hashed `COALESCE(a.id IN (...), FALSE)` like `classified`, never a `NOT EXISTS` (that was 19 s for a page of
200,000 columns). Only `assetListFilter` sets `AssetFilter.hasWaitingSuggestions`, so the graph, the query language, saved queries and the tools
of a key do not have it (a key cannot search, filter or enumerate by what waits; only the per-asset number `suggestionsOfOthers` of `get_asset` exists), and nothing that was suggested is in the
answer: `SuggestionSeparationTest` pins all of it, and `SuggestionCountsTest` the agreement of the number, the filter and the list.

**Suggested links on the graph** (`suggestions/SuggestedGraphLinks.kt`, `SuggestionLinkScope.kt`). The second exception. `POST /api/v1/graph/suggested-links`
takes the level and the ids of the nodes on screen (1 to 500, the graph's own cap; a read sent as a POST because 500 ids do not fit in an address,
as `POST /query` is) and answers the lines that waiting (`PENDING`) LINK suggestions stand for between those nodes, rolled up as the graph rolls up
confirmed links (schema, table or column of each end; a line from a node to itself is left out; `DUPLICATES` has no direction), with the link kind,
`ADD` or `REMOVE` (a waiting correction of a link changes no line and is left out in SQL), and `count`; at most 1,000 lines, the busiest first, `truncated` when there were more. It is a read of its own that lives in `suggestions/`
(`GET /graph` and `catalog/Graph*.kt` contain no mention of suggestions: `SuggestionSeparationTest` pins both, and that `/graph` is byte-identical with and without waiting
suggestions), it reads through the one definition of "waiting" (`SuggestionFilter().conditions(Reach.EVERYTHING)`, the same as the counts), and the answer has no field for a text, a note, a
key or a person. Its statement joins the nodes as a `MATERIALIZED` CTE of `unnest` and runs under `SET LOCAL plan_cache_mode = force_custom_plan`: `= ANY(CAST($1 AS bigint[]))` re-parsed
the array for every row (1.5 s) and the generic plan took the ten-row estimate for `unnest($1)` (1.4 s); joined, 60 to 150 ms for 500 nodes and 9,000 to 69,000 waiting
link suggestions among 200,000 columns. A click leads to the suggestions list narrowed to the line: `GET /suggestions` takes `linkFromId` and `linkToId` (the
asset or anything inside it, as the graph rolls them up; the other way too for `DUPLICATES`), `linkKind` and `linkAction`, which read the same `within` and lift definitions as the overlay (`SuggestionLinkScope`),
so the `total` of the list equals the `count` of the line at every level (`SuggestedGraphLinksTest` checks every line of every level, and that an answer cut at its limit says `truncated` and keeps the busiest lines in order). Only a person's session reaches it (an integration key of any scope gets `401`, like the counts); no tool, query-language property or saved query has it.
Where the exception ends: nothing on the graph decides, approves or rejects anything.

**Who reads suggestions.** People read all of them (`GET /api/v1/suggestions`, the whole page). An agent reads only its OWN, through the
tools `list_suggestions` and `get_asset` (`integration-api.md` "What a key reads"): `SuggestionService.listOwn` and `aboutAsset` take the
key from the authenticated principal and ignore any key a filter carries, and return `OwnSuggestion`, a type with no field for another
key, a person or an earlier rejection, so no query has to be trusted to leave something out. The reason a person wrote is for the key
whose suggestion it was; of another key's suggestions an agent learns only how many wait about an asset. An agent is never told `RIVAL` (it reads `OK`): by changing its own value it would learn what another key has waiting. The fact is worded by
`factName` (`SuggestionModel.kt`), the one mapping that `refused` of the write tools uses as well.

- A key has at most one PENDING row per asset and fact (`subject`): an identical repeat stores nothing and **keeps the old row with its
  old base**, even when the field has changed since. A repeat never renews a row: an agent that reruns blindly every night must not
  remove the "changed since" protection, which tells the reviewer the suggestion was made against something else. A correction (other
  content) deletes the row and inserts a new one with a new id (the content of a row never changes, so approving id N approves what
  the reviewer saw for id N) that **inherits the base hash AND `created_at` of the row it replaces**: a reworded nightly rerun after a
  person edited the field must not renew the "changed since" protection, so it stays `CHANGED_SINCE`. `createdAt` therefore means
  "first suggested" (list sort, the windows of `CLASSIFICATION_TOUCHED` and the link checks all start there: a touch between the first
  suggestion and its correction still counts). The base of a row about a link follows its own rule (`baseHashOf`; "A correction"
  below), its `created_at` does not. Otherwise only a **withdrawal** (the catalog now says the same, or the opposite of a classification)
  and then suggesting again start afresh, with a new base and a new `created_at`. A fact the catalog already says is not stored and takes the key's pending row back, so
  the opposite of a pending classification suggestion withdraws it. Another key may have the same fact pending beside it.
- **A key takes back its own waiting suggestions** (MCP `withdraw_suggestions`, `SuggestionTakeBack.kt`, up to 100 ids): its own is the
  `client_id` of the key that calls and nothing else (not the same name or service account, nor a key made after a rotation; a revoked key
  cannot call, so only a person decides what it left). The row is deleted and leaves no history, so counts, badges, the graph overlay, the
  cap and the mail, all read from waiting rows, follow. An id that is not a waiting suggestion of the key (another key's, decided, closed,
  replaced, unknown) is left and answered alike, so nothing can be probed. A key cannot take back a rejected row, so what was said no to
  stays refused until a person approves it or reopens it ("Reopening"); a new suggestion of the same fact starts again, with a new base
  and a new `created_at`.
- **Reopening** (`POST /api/v1/suggestions/{id}/reopen`, `reopenSuggestion` in `SuggestionTakeBack.kt`): any signed-in person makes a
  REJECTED suggestion wait again, also one somebody else rejected and one of a revoked key. It is the same row: id, content, first date
  and base stay; status goes back to PENDING and who rejected it, when and why are cleared (the audit log keeps who rejected and who
  reopened, never the reason). Nothing in the catalog changes and no history is written. **The request names `decidedAt`**, the time of
  the rejection as the person saw it in the list: a row that somebody else reopened and rejected again since is another decision, with a
  reason they have not read, so it is not taken back. The answers, each before the next: `400` for a body without a `decidedAt`; `403`
  for a service account, before anything is read; `404` (no such suggestion, or its asset is DELETED); `409`
  `suggestion-not-rejected`; `409` `suggestion-decided-again` (the rejection is not the one that was seen; the answer says neither who
  nor why); `409` `suggestion-end-gone` (the other end of a link has left the catalog, or the reference to Toadie to remove is gone); `409` `suggestion-fact-waiting` (the same key
  has another suggestion waiting about the same fact: decide that one first). Its condition is then judged like any waiting row's: `CHANGED_SINCE` when the catalog changed since it was made, `ASSET_REMOVED`, `ALREADY_SO`,
  `CLASSIFICATION_GONE`, `OWNER_GONE` and `LINK_GONE` for what left (none of these stops the reopening; such a row can be rejected again), and
  `REJECTED_BEFORE` while another rejection of the same content stands. The mail goes by the first date, which a reopen keeps,
  so the row is news only to a person who has had no mail since it was first made (or has turned the mail off and on again). It is not
  held against the key's cap when it is reopened (the key's next call that adds is). For its key it is a waiting row like any other:
  the key may correct it or take it back. An APPROVED one is not reopened: undoing it is an ordinary edit with its own history line,
  a waiting row would read `ALREADY_SO`, and flipping it would bring back older rejections that the approval outweighs. An OBSOLETE one
  never is.
- **Owner** (`SuggestedOwner`, kind `OWNER`, actions `SET` and `CLEAR`, subject `owner`: one fact per asset; V23 adds `suggestions.owner_id`, a foreign key `ON DELETE RESTRICT` that only an OWNER SET row has, `ck_suggestions_owner_sets_one` and `ck_suggestions_owner_only_for_owner`). Only a database, schema or table has one (`requireOwnable`), and the owner must exist and not be deleted when it is suggested. Its base is the md5 of the asset's OWN `owner_id` as text (`md5('')` says it had none; no base is `CHANGED_SINCE`, failing closed), so an owner whose key was renamed is still the same one. The asset's own owner judges `ALREADY_SO` (a CLEAR is already so when it has none of its own, whatever it inherits), `CHANGED_SINCE` (the identity differs from the base) and `RIVAL` (another owner or the clearing); what was rejected is the same asset, action and owner. `OWNER_GONE` (the suggested owner is deleted) comes right after `CLASSIFICATION_GONE`: it cannot be approved, not with `force` and not with an edit to another owner (`409` `owner-gone`; reject it). An approval locks the suggested owners `FOR SHARE` after the classifications and the owner delete locks the owner `FOR UPDATE`, so a delete that races an approval either comes first (the row is `OWNER_GONE`) or finds the owner in use. **Approving one** takes `ownerId` as the edit of an OWNER SET row (another owner; `400` for an unknown or deleted one, or on another kind); the history line is the ordinary `owner.from`/`owner.to` with `suggestedBy` and, for an edit, `suggestionEdited`. An agent reads its own as the owner's key (`OwnSuggestion.owner`; `factName` is `owner`), and the list shows `owner` (the suggested one) and `current.owner` (the asset's own). For a PENDING one the people's list also says `current.toadieOwner`, the owner that a team of Toadie gives the asset itself, never an inherited one (`markToadieOwners`: one statement for a page, none where no row asks, and no key reads it), so that a person sees before approving that another owner makes a question ("Owners to decide"). It warns and is not checked when they approve. Nothing that reads confirmed metadata reads it: `SuggestionSeparationTest` pins it for the lists, the detail, the query language, the overview, the graph and the tools.
- **Reference to Toadie** (`SuggestedReferenceAddition`, `SuggestedReferenceRemoval`, kind `REFERENCE`, actions `ADD` and `REMOVE`; `SuggestionReferenceWrites.kt`
  and `SuggestionReferenceReads.kt`; V32 adds `suggestions.toadie_kind`, `toadie_blueprint`, `toadie_identifier` and `reference_id`, which only such a row has,
  the last one only a REMOVE; V33 adds `toadie_id` and `toadie_ids_era`, which only an ADD may have). An agent makes one with `add_toadie_references` and `remove_toadie_reference` ([integration-api.md](integration-api.md) "Adding and removing references to Toadie").
  - **What it means.** The row keeps the names as they were given (a REMOVE those the reference went by when it was suggested), and an ADD whose
    names meant an entity also keeps that entity's id (`toadie_id`) with the era of ids it is one of (`toadie_ids_era`). What a waiting ADD means is
    worked out whenever the row is read, one definition (`SuggestionReferenceReads.kt`): **the entity of that id** while the era is the copy's own, the
    entity is there, Toadie is read and no reading is held back; **else what the names mean** (`toadieEntityMeant`, `toadie/ToadieReferenceIds.kt`:
    none while the server does not read Toadie or a reading is held back). So a rename changes nothing, an entity that takes the old name is not
    meant, and after an accepted reading (another Toadie, or a restored one, whose ids may be other entities') only the names count. A row without
    an id (it meant none when it was suggested, or is from before V33) is judged by its names alone. No reading of Toadie writes a suggestion.
    The subject is `ref:<KIND>:<md5 of the two names as given, without case>` or `unref:<reference id>`: a key that names the same entity by its
    new name makes a second row, and whichever is approved first makes the other `ALREADY_SO`. Waiting rows that mean one entity, under whatever names,
    make one reference when approved together if they have one note; with other notes (none and a blank one are the same) they are `RIVAL`, also
    of one key, so that no note is lost unseen. Two rows written with the same names that keep two different entities of one era are about two
    facts, and no rivals.
  - **Adding one** is judged as one an agent adds at once: a column, an asset that is not ACTIVE, bad names or a hidden character in the note are a `400`, and so is
    an entity that the copy does not have while it can be asked, unless the asset says that reference already, or the key has that very suggestion waiting (the same asset,
    relation and names, without case: its entity was renamed since), so that a rerun is not refused: it counts as already waiting, or with another
    note replaces the row, which keeps its base, id and era. While the copy cannot be asked the names are taken as they are. A team or a person of Toadie is refused before anything is looked up. A **removal** names a reference of the asset by its id: `404` for one that is not there,
    and for one that means a team or a person.
  - **`base_hash`** of an ADD is the md5 of the id of the entity its names meant (`md5('')` for none; a reworded repeat keeps it, and the id and era with it, unless it was none: then it takes all three from the reading of that call. Where the names of the repeat mean ANOTHER entity than the kept
    one, the row keeps the base and drops the id and era: it goes by its names, which the old hash does not match, so it reads `CHANGED_SINCE`,
    as a fresh look at the names would otherwise be passed off as the old one); a REMOVE has none, since the id of a reference is never used again. It judges what the row means now, so an entity that is gone whose name another one took reads as changed.
  - `ALREADY_SO`: the asset has the same reference of its own (`SAME_REFERENCE_SQL`, the rule of the references themselves, so by the entity and whatever the note),
    or the one to remove is gone. `CHANGED_SINCE`, for an ADD only: it meant an entity and means another or none now (a rename alone is neither), which is also so while the copy cannot be
    asked (an ADD without a base fails closed), or it means none while the copy can be asked (one suggested while it could not be), or a reference of that kind was removed from the asset since (`REFERENCE_REMOVED` in its history) under the names given or those the kept entity has now (the history has names only: one entered under a name the entity had only in between is not found, and one taken off under the given names counts also where it meant another entity that had taken them, which fails closed); names that
    meant none may have come to mean one, as a reading does for every reference. `RIVAL`: another
    key's waiting row for the same names with another note (not one that keeps another entity of the same era); for an ADD also a waiting ADD of
    the same relation under other names that means the same entity and has another note, whichever key made it; and for a REMOVE also a waiting
    ADD of the same reference, whichever key made it.
  - What was rejected is the asset, the relation and **the entity the row kept**, **whatever the note**, as for a link to add (a REMOVE: the reference).
    So it stays refused under the entity's new name, and an entity that takes the old name is not refused for it. Where either of the two rows kept
    none (from before V33, or made while its names meant none or could not be asked), or their ids are of two eras, the names as given count: then a
    rename frees them, and whoever takes the name inherits the no. A decision about a row whose entity has left Toadie by then is about its
    names, which may already show a newcomer: the row gives up its id as it is decided (`KEPT_ENTITY_LEFT`; not while the copy cannot be asked).
  - The list shows `reference` (read for the whole page in one statement, `suggestedReferences`): names, title and state, the last two always of NOW. Of a reference to
    remove that is still there it says what the asset's own list says, its names of now and `GONE` included; of an ADD the names that the entity it means has now, or
    those given where it means none; of a removal whose reference is gone those of the row. Then title and state are of the entity meant: `CURRENT`, `UNKNOWN`
    (never `GONE`), or `NOT_READ` while the copy cannot be asked. `suggestedAs` (`blueprint`, `identifier`) has the names given to an ADD, pending or decided, where the names
    shown are not byte for byte those; null otherwise. A key is told none of this: `OwnSuggestion.fact` keeps the names it wrote. `current.owner` is the asset's own owner, because a `SAME` reference can bring one from Toadie, and `current.text` of a REMOVE is the note on the reference as it is now (null once it is gone; what a key reads of its own has no `current`). An agent reads the
    fact as `reference:<KIND>:<blueprint>/<identifier>` or `unreference:<reference id>`.
  - **Approving** (`SuggestionReferenceApproval.kt`) writes the reference as the approver's own (`created_by`, so `byAgent` is false), with the note of the suggestion,
    the entity the row means in the statement that judged it and **the names that entity has then**, as a person would have typed them (the names given where it means none), and one `REFERENCE_ADDED` or `REFERENCE_REMOVED` line with `suggestedBy`; no revision. Removals come first, then
    the additions in id order, each only while the asset has fewer than 50 of its own: in bulk the rest are `LIMIT`, and one alone is a `409` (`limit`) that names
    references. Rows that say the same (one entity, or the same names where they mean none; one reference to remove) make one change whose line names every key.
    `force` passes `CHANGED_SINCE`, `REJECTED_BEFORE` and `RIVAL`, never `ASSET_REMOVED` nor the limit; what is added is what the row means NOW, also none, as
    when a person types its names. **The one thing a person may change is the note of one to add** (`text` of approving one; the rules
    of a note typed by hand; a blank one is no note, the same words as the agent's are no edit): the entity and the relation are
    what was suggested, and one to remove takes nothing (`400`). The line then also has `suggestionEdited`. A reference the asset
    has already keeps its note, so approving with another one is a `409` (`already-so`). A bulk approval changes nothing.
  - **`ownerEffect`** (`markOwnerEffects`, people's list only, one statement for a page): the owner that Toadie gives the asset by its own references now and after this
    suggestion alone, null when the two are the same, and for a row that is not PENDING, not `SAME`, `ALREADY_SO` or `ASSET_REMOVED`. It is the rule of the owners themselves (`toadieOwned`), so
    an entity of a second team shows as an owner taken away. It says nothing of the hand-set owner, which wins over both and is in `current.owner`, nor how many assets below
    would follow, and an approval does not check it.
  - Nothing that reads confirmed metadata reads it: no owner from Toadie, no question which owner counts, no reference on an asset's or an entity's page, no query result
    (`SuggestionSeparationTest`; `SuggestionReferenceTest` and `SuggestionReferenceApprovalTest` have the rest).
- A text suggestion remembers the md5 of the text it would replace (`base_hash`), so a later hand edit can be told from a stale
  suggestion. A classification suggestion carries no base: it is judged against the present AND against the asset's history (see `CHANGED_SINCE` below).
- What the table itself guarantees about who decides: an APPROVED or REJECTED row names its decider (`ck_suggestions_decider_present`),
  and nobody decides a suggestion with the service account that made it (`ck_suggestions_decider`). It cannot tell that another
  service account is one: that no service account ever approves or rejects is the service's rule (the deciding steps), and no route
  or tool a key can reach decides.
- At most 2,000 PENDING rows per key (`MAX_PENDING_PER_KEY`); a call that would raise the number past it is a `409` and stores none of
  its facts. A call that does not raise the number (replacing, withdrawing, repeating) is never refused, even over the cap.
- Texts are judged as if typed by hand (`optionalText`) and, because an agent wrote them, also refused when they hide something from a reviewer
  (`optionalAgentText`, `requireNoInvisibleCharacters` in `infra/validation/Text.kt`, judged before trimming): the bidi controls (U+202A-202E,
  U+2066-2069, U+200E, U+200F, U+061C), the zero-width and invisible characters (U+200B, U+2060-2064, U+FEFF, U+180E, U+00AD), U+2028 and U+2029,
  the tag block (U+E0000-E007F) and U+FFF9-FFFB are a `400` that names the field and the code point and never the text; U+200C and U+200D
  stay allowed (Persian, emoji). This is for the description, the origin note and the note of a link or of a reference to Toadie of `suggest()`, for the same fields of a
  `trusted` key's direct write (the same agent), and for the REASON of a rejection (an agent reads it). What a person types, and the
  text of a reviewer's edit when approving, keep the rule above: people paste from other programs. A blank one proposes to clear the field, and one with half of a character
  (an emoji cut in two) is a `400` that names the field, for hand-typed text too, because the database would store a `?`. The text of a suggestion is never
  in a log, an audit event or an error message.
- Whether a pending suggestion could be approved now is its **condition**, computed from the catalog on every read and never stored
  (`SUGGESTION_CONDITION`, ONE SQL expression in `suggestions/SuggestionReads.kt`). `GET /api/v1/suggestions` filters and answers
  with it, and a decision judges with the same text, so a suggestion shown as ready is the one a decision finds ready. A decision
  first takes its locks (the databases `FOR SHARE`, the suggestion rows, the asset rows, the classifications) and evaluates the
  condition in a SEPARATE, later statement of its transaction, which is what makes the answer hold for the write; the rival check
  and the rejection check read rows nobody locked, so they are advisory. The first that holds wins: `ASSET_REMOVED` (the asset, or for a link either end, also
  of a removal, is not ACTIVE), `CLASSIFICATION_GONE` (soft-deleted), `OWNER_GONE` (the suggested owner is soft-deleted), `LINK_GONE` (the link a correction names was deleted, or the correction does not fit it: "Links" below), `ALREADY_SO` (the catalog already says it, which also settles a text that was
  edited to the suggested one meanwhile; a classification ADD or REMOVE is judged by the asset's OWN marks, never by inherited
  ones; the LINK branches are in "Links" below, the REFERENCE ones in "Reference to Toadie" above), `CHANGED_SINCE` (a text or origin whose md5 is no longer `base_hash`; **fails closed**: a text or origin suggestion with no
  `base_hash` counts as changed. A classification row is changed when the asset has a `METADATA_CHANGED` event at or after the
  suggestion whose `classifications.added` or `.removed` names THIS classification's key, so a removal that somebody undid is not
  carried out in bulk, and a change of another classification does not count; an event that names `classifications` but lists neither,
  because the lists are withheld when long, counts as touching it. This reads the event encoding (`EventChanges.kt`), and
  `SuggestionApprovalTest` pins it through the real edit path. A classification that was renamed since is not recognised in older
  events; a link row and a reference to Toadie have their own, "Links" below and "Reference to Toadie" above), `REJECTED_BEFORE` (a person rejected this content, whichever key suggested it, and no
  unedited approval of it came after; for a reference to Toadie no approval at all, with the agent's note or another: "What was rejected stays refused" below), `RIVAL` (another PENDING row with the same asset and
  `subject` that says something else: another action, text, origin or link detail; two keys that say the SAME are no rivals; only another key's row can be one, since a key has one per fact, and a revoked
  key's row still is; a link and a reference to Toadie have more kinds, in their own sections), `OK`. A decided row has none. They are judged in the order `ALREADY_SO`,
  `CHANGED_SINCE`, `REJECTED_BEFORE`, `RIVAL`. Of two contradicting rows the one that is already so is marked approved, and the other is
  judged on its own afterwards, which a bulk approval may then apply. `ALREADY_SO` also goes before `REJECTED_BEFORE`: somebody entered
  by hand what was once rejected, so approving it changes nothing and counts as the newer decision about that content.
- **The condition's stamp** (`conditionStamp`, `CONDITION_STAMP` beside `SUGGESTION_CONDITION`): a hash that a pending row carries, made
  in the statement that judges its condition, so that approving over the condition passes only what was seen. The condition's name is
  the first reason that holds, so it stays when a second one joins it (an earlier rejection behind `CHANGED_SINCE`) or when the same
  sort of thing happens again (a link added and taken off once more). The stamp covers, each by itself: whether `CHANGED_SINCE` holds,
  the newest standing rejection by its id and when it was decided (a row reopened and rejected again is another "no"), the rivals by
  their ids, the states of the asset and of the other end of a link, the number and the greatest id of the events in the asset's
  history since the suggestion (both, because a smaller id can commit later), for the removal of a link whether the database has
  declared its edge since (an import writes a column's link into the table's history, not the column's), and for a reference to add
  the entity its names mean. It is worked out only for what `force` can pass and for `ALREADY_SO`, which an edit can
  turn into that; an `OK` row and one that no `force` passes have the hash of nothing, which is another one as soon as there is
  something to pass, and the list does not read their history. Nothing is stored (no migration). It is for people: no key reads it.
- The list shows where an asset is now (`asset`, `table`, `target`: a rename is followed) and where it was when suggested
  (`suggestedPath`, `suggestedTargetPath`). A suggestion whose asset is DELETED (its database left the catalog) is in no answer, for
  any status, in the count and the page alike; a link whose other end is gone has a null `target` and the remembered path says where
  it was. `databaseId`, `schemaId` and `tableId` judge the asset (a link's source); only `assetId` finds either end. Paths sort with
  the asset's id before the suggestion's, in both directions, so one asset's suggestions stay together. A revoked key's suggestions
  stay and are flagged (`client.revoked`). So is, for people only, a pending one that its key, not revoked, could not suggest today
  because an administrator narrowed its access since (`keyNarrowed`: a scope below `write`, or a reach that no longer allows it, judged
  by `catalog/Reach.kt` in `SuggestionKeyAccess.kt`); it changes neither the condition, nor what can be approved, nor a filter or
  count. A pending row also carries `earlierRejection` (reason, when, by whom): the newest rejection of
  its content that still stands, whatever its condition says (`LEFT JOIN LATERAL` in the page query, so the count and the ids cost
  nothing for it).
- `suggest()` (`SuggestionService`) refuses an asset that is not ACTIVE with `404`, and locks like every other writer to the catalog:
  the databases first (`FOR SHARE`), then the key's own rows (`persistence.md` "Locks and cooperating writers").
- **Rejecting** (`POST /api/v1/suggestions/reject`, `SuggestionService.reject`; any signed-in person): up to 500 ids with one optional reason,
  one trimmed line of at most 500 characters (a line break or control character is a `400`, a blank one is none). It changes nothing in the
  catalog: no metadata, no revision, no history. Locks: the databases of every asset the rows name (`FOR SHARE`), then the rows
  (`FOR UPDATE`, in id order); the steps (`SuggestionDecisions.kt`: refuse a service account, lock, mark) are the ones an approval takes
  too. A partial outcome is a `200` with `skipped`: an id that is not pending (decided, taken back, replaced, closed, unknown, or about an
  asset that is DELETED) is `NOT_PENDING`, all alike, so a decider cannot tell which. The reason and the suggested text are in no audit
  event and no log (`suggestion.rejected` has counts only).
- **Approving** (`POST /api/v1/suggestions/approve`, `SuggestionService.approve`; any signed-in person): up to 500 ids, each once. What a person
  approves becomes metadata as if they had typed it: THEY are the author (`assets.annotated_by`, `asset_classifications.added_by`, the
  event's user), never the agent, so "via an agent" keeps meaning "entered by an agent, reviewed by nobody". The history line is the
  ordinary `METADATA_CHANGED` with one more param, `suggestedBy`: display text naming the keys whose suggestions that line applied (a key's name may contain commas: not a list to split), each once, in the
  order of their first suggestion, comma and space apart (two keys' facts landing on one asset share one line and one list; the line does
  not say which key made which fact). Order, in `SuggestionApproval.kt`: refuse a service account; the databases `FOR SHARE`; the suggestion
  rows `FOR UPDATE` in id order; the asset rows `FOR NO KEY UPDATE` in id order; the classifications `FOR SHARE` in id order; for a reference to Toadie the share of the copy's status row; the owners `FOR SHARE` in one statement, in id order (the suggested ones, the one the person picked and the one each asset with an OWNER row has now); the links to remove or correct; for a reference the references' table, then the rows to remove (`.claude/docs/persistence.md` "The Toadie copy"); THEN, in a
  statement of its own, `SUGGESTION_CONDITION` of every row at once; then ONE `changeMetadata` call (one event and one revision per asset,
  however many facts it took); then the rows are marked APPROVED, in the same transaction. Only `OK` is applied. `ALREADY_SO` is marked
  approved and writes no event and no revision. Every other condition is skipped with its reason, stays pending, and is judged again
  next time, so a bulk approval never overwrites what somebody changed since, never overrides what a person rejected (`REJECTED_BEFORE`) and never picks between rivals. Rows of one request are
  judged against the catalog as it is, not as the request would leave it: two rival rows (another action or value) sent together are both `RIVAL`, two rows that say the same are both approved as one change; two
  classifications of one asset that pass the limit of 50 only together are applied removals first, then additions in id order, and the
  one that does not fit is `LIMIT` (the asset's other facts still go in); the same id twice is one. A suggested link is applied as
  "Links" below says, a reference as "Reference to Toadie" above says. `decided` counts the rows marked approved; `changed` counts an asset once when the approval gave it a history
  line: its metadata changed (one event, one revision), it is an end of a link that was added, removed or changed (one event per
  link, both ends, no revision), so one link is two, or a reference to Toadie of its own was added or removed (one event each, no revision). The audit event `asset.metadata_bulk_updated` counts only the first sort. An
  approval and a hand edit of one field meet at the asset row lock: whoever is second sees the other (the approval then finds
  `CHANGED_SINCE`; the hand edit with the revision it read gets `409`).
- **Approving one** (`POST /api/v1/suggestions/{id}/approve`, `SuggestionService.approveOne`, `SuggestionApproveOne.kt`; any signed-in person):
  what the bulk approval cannot do. The same locks in the same order and the same condition fragment, read in a statement of its own
  after them; the same `changeMetadata` call, with the approver as the author. Unlike the bulk approval a refusal is an error, and its
  vocabulary is the bulk approval's: `SuggestionSkipReason` carries the message and the problem `type`
  `urn:hypatia:suggestion-<why>` (stable, listed in the contract), and `SuggestionCondition.skipReason()` is the ONE mapping from a
  condition to it, so a new condition is added in those two places and the single approval has it. A person's edit does not lift
  `REJECTED_BEFORE` (what was rejected is the agent's content): approving over it is `force`. That is how one person may reject a row and
  then approve the identical row of another key: one at a time, knowingly, never in bulk. **The edit**: `text`
  (a description or an origin note, never blank; the note of a reference to Toadie to add, where blank means none; judged as when typed by hand), `origin` (an origin) or `ownerId` (an owner suggestion that sets one) replaces the agent's value; an
  absent or null field keeps it; a field that does not fit the kind is `400` (a classification takes none; a reference to Toadie takes only `text`, one to add; a link takes only a
  `transformation`, and only a link to add or to correct that is DERIVED_FROM). A value equal to the agent's is no edit. The row keeps the agent's content; `edited` is
  true only when the applied value differs, and then the history line also has `suggestionEdited` = `true` beside `suggestedBy` (the
  words are the person's). An edited value the catalog already says is approved and changes nothing, whatever the condition of the
  agent's row (a rival is not picked, nothing is overwritten), for a correction of a link too; an agent's value that is already so,
  replaced by an edit, counts as `CHANGED_SINCE` (the person replaces what somebody typed; for a link it is `already-so`, below). **`revision`**, the asset's as the person saw it, is checked whenever it
  is sent, for a link too (`409` `revision-changed`); **`force`** needs it and the row's `conditionStamp` (`400` without either, and for a stamp without `force`) and carries over `CHANGED_SINCE`, `REJECTED_BEFORE`, `RIVAL` and
  `ASSET_REMOVED` (not for a link or a reference to Toadie) and nothing else: never `CLASSIFICATION_GONE` (also under a removed asset), `OWNER_GONE`, the limit of 50
  classifications or of 50 references, the removed link of a correction (`LINK_GONE`), an end of a link that has left its database, a suggestion that is not pending, or an asset that is DELETED. Without `force` only `OK` and `ALREADY_SO` go through. **What
  `force` passes was seen**: where it carries the row over a condition, the stamp read under the locks must be the one sent, else `409`
  `condition-changed` and nothing changes; a row that is `OK` or `ALREADY_SO` by then needs no comparing. The person's edit is no part
  of the stamp, so an `ALREADY_SO` row of metadata that they edit (forced as `CHANGED_SINCE`) needs it like the rest. **The
  order of the answers**: `400` for a request wrong on its face (`force` without `revision` or `conditionStamp`, `conditionStamp` or
  `linkSeen` without `force`, a too long or malformed `text`; no row is looked at); `404` (never existed, replaced, taken back, or its asset DELETED: all alike, whatever the body); `409` not pending; `400`
  for an edit that does not fit the kind, a blank `text` for anything but a reference's note among them (and for `linkSeen` on what neither corrects nor removes a link, or a forced correction
  or removal without it); `409` for what `force` cannot pass (classification gone, owner gone, limit; for a reference also the removed asset, and a reference that is there already when the person changed its note, `already-so`; for a link also
  the removed link of a correction, `link-gone`, and a link that is there already when the person changed its transformation:
  problem type `already-so`, "change it directly", because approving would drop what they asked for); `409` revision
  changed (for a link the source's, read and not locked: a link takes no revision; or `linkSeen`, below); `409` for the conditions `force` passes (without `force` the condition's own type, with it `condition-changed`). Approving one of two rivals leaves the other pending, and it then reads
  `CHANGED_SINCE` (the field it would replace is another now). An approval with `edited = true` is not an approval of the agent's
  content for what was rejected (below), except of a reference to Toadie.
- **Links** (`SuggestedLink`, `SuggestedLinkRemoval`; `SuggestionLinkWrites.kt`, `SuggestionLinkApproval.kt`). A link is added,
  removed, or corrected (below, "A correction"). A link is a fact about its
  SOURCE asset and names its other end (`target_id`, and `target_path` as it was). **Subject**: `link:<KIND>:<target id>` to add,
  `unlink:<link id>` to remove (V11's comment). A symmetric link (DUPLICATES) is stored in one direction, lower id first, by the same
  `LinkRequest.normalized()` a direct write uses, so it is ONE fact whichever end an agent names first. A removal names the stored
  link, whose kind, source and target are copied into the row. The note of a link is text: it is the row's `text_value`, judged
  like any note, and never in a log, an audit event, an error or a condition.
  - **A correction** (`kind` LINK, `action` CHANGE) changes the note and the transformation of a link people or agents entered; one
    the database declares cannot be corrected (such a row is `LINK_GONE`, below). The row carries the FULL
    after-state: `text_value` is the note and `transformation` the transformation the link would have, NULL for none. It has the
    **subject of a removal of that link** (`unlink:<link id>`: the subject names the link, the action says what happens to it), the
    link's `link_id`, `link_kind`, `target_id` and `target_path`; an addition has no `base_hash`; a correction and a removal have
    the hash of the note and transformation their link said when the call read it (`linkContentHash`). So a key has ONE waiting row per link, a
    correction and its removal replace each other, and `factName` words it `change:<link id>`. No migration: the columns are those of
    V11. `update_links` stores one (`SuggestedLinkChange`; `integration-api.md` "Suggesting and applying"): a field the call leaves
    out is stored as the link has it. The row's `base_hash` belongs to that same reading, so that any other edit, one not yet
    committed at the reading too, makes it read `CHANGED_SINCE`. One that replaces the key's waiting correction keeps that row's
    base while the link still says what it stands for, and gets none when it says something else: the fields it keeps are of the
    newer reading, so it stays `CHANGED_SINCE`, also once the link is changed back, until it is withdrawn. A correction and a
    removal that replace each other take the base of their own reading and keep the date, so a removal that replaces a correction
    reads `CHANGED_SINCE` at once after a hand edit (fails closed). A correction that says what the link says is `unchanged`. A reviewer is shown the link's note and
    transformation as they are now (`current`), for a removal too: they are what it would delete.
  - **Forcing a correction or a removal** says what was seen. An edit of a link moves no revision, so the source's revision does
    not show that somebody wrote on the link since the page was read; a person must not replace or delete words they never saw
    (the history keeps the note, but nobody would look for one they never knew of). A forced approval therefore carries
    `linkSeen` (`{text, transformation}`, the two of `current`; `400` without it, without `force` or on anything else), compared
    exactly under the link's row lock: a difference is `409` `revision-changed` and changes nothing. A removal whose link is gone
    already is `ALREADY_SO` (its id is never used again): nothing can be deleted unseen, so it is approved with nothing written
    and its `linkSeen` is compared with nothing.
  - **What a changed link said before** is in the history of both ends: `LINK_CHANGED` names the fields that changed (`changed`:
    `transformation`, `note`) with `<field>.from`/`.to`, for a person's edit, a `trusted` key's and an approved correction alike
    (all pass `changeEditableLink`). The note is stored in full (`persistence.md` "Event tables", the named exception). Entries
    written before have none of these keys.
  - **Validation as a direct write**, all or none, after the databases of EVERY asset the call names (both ends, also of a removal) are
    shared: `400` for what `linkProblem` says (same ends, other kinds, a table with a column, an end that is unknown or not active) and
    for a transformation on anything but DERIVED_FROM; `404` for a link to remove or to correct that
    is not there, `409` for one the database declares, then `400` for a transformation on a correction of a link that is not
    DERIVED_FROM and for one whose end is not active any more (it could not be approved), naming the end by its path and never by an
    id ("… is no longer in its database"). So no correction is ever stored that an approval could not write. An edge that is there, whoever
    entered it or whether the database declares it, is a fact the catalog already says: nothing is stored for it, as for a
    classification (`unchanged`, or `withdrawn` when the key had it pending; the same as the key's own waiting row is `alreadyWaiting`). The same link twice in one call, added or corrected, is one fact and the first wins; the call is not refused for it. A link
    row is read and never locked by `suggest()`.
  - **Condition branches** (the one fragment): `ASSET_REMOVED` as above. `ALREADY_SO`: a link to add whose edge (kind, source, target) is
    there, whoever entered or declared it and whatever its note or transformation say (a suggestion to add never changes a link that
    exists, and it is what `add_links` does with an existing one); a link to remove whose id is gone (link ids
    are never reused); a correction whose link has that note and that transformation. A correction of a link that is gone is
    `LINK_GONE`, judged before `ALREADY_SO` (which names every link action: an `ELSE` there would read such a row as already so).
    So is a correction the app does not write, which a bulk approval therefore skips and does not fail on: the link of its id is
    there but is a database's, has another kind or other ends than the row, or takes no transformation and the row has one (its
    `current` is then null too). `CHANGED_SINCE` of a correction is judged by content, as a text is: the link of its id no longer says what `base_hash`
    remembers (no note and an empty one are told apart; a row without a base counts as changed), whatever the history says, so a
    link changed and changed back reads as before. A removal is judged by the same hash (one stored before
    removals had it has none and is judged by the history alone) and, like an addition, by the history (fails closed, the same
    millisecond counts, and two application clocks are compared): the history of the source has a `LINK_ADDED`,
    `LINK_REMOVED` or `LINK_CHANGED` event at or after the suggestion for this kind, `direction` `OUT` and `otherId`: somebody added
    and took back the edge, or changed the note or transformation of the link the agent judged to be removed; and, for a removal only, the database
    declared the same edge since (a `DATABASE` link created at or after the suggestion: removing the person's row would not make the
    edge go; a link that was declared before is a known state and does not count). This reads the event encoding (`linkEventParams`),
    and `SuggestionLinkTest` pins it through the real write path. `RIVAL`, besides a row of the same subject that says something else
    (another note or transformation): a pending addition of an edge and a pending removal of a link of that edge, of any keys,
    because their subjects differ and they contradict, the removal counting only while its link still exists (once it is gone the
    removal is `ALREADY_SO` and an addition of the edge is nobody's rival; the edge's own addition is `ALREADY_SO` whenever the link
    exists, so it is approved as so and the removal is judged on its own afterwards). A correction is no part of this second kind (a
    waiting addition of the edge it corrects is already so and disputes nothing); it rivals a removal of its link, and another
    correction that says something else, because they share the subject. A database-owned link never changes owner, so no condition
    names that case.
  - **Approving** a link (bulk and single) enters it as a person's: `insertLink` / `removeEditableLink` in the same transaction, the
    approver as author, provenance `USER`, both ends get `LINK_ADDED` / `LINK_REMOVED` with `suggestedBy` (and `suggestionEdited`
    when the person changed the transformation, single approval only). Rows of one request that make the same link (two keys that
    suggested the same edge, with the same note and transformation, or the removal of one link) make it ONCE and every one of them is
    approved. A correction is applied with `changeEditableLink`, the write of a person's edit: the link keeps its id, provenance,
    author and creation time (so the decisions about results to check on its columns stay, being about columns and a
    classification), and both ends get `LINK_CHANGED` with `suggestedBy` (and `suggestionEdited`); two rows that say the same are
    applied once. Removals first in the order of the link ids, then corrections in that order, then additions in the order of their
    edges, whatever the order of the suggestions: see the lock order in `persistence.md`. An approved link takes no revision (a `revision` that is sent is still
    checked against the source's). Insertion is `ON CONFLICT DO NOTHING`: when somebody entered the edge between the judgement and
    the insert (another approval, a hand-made link), the rows are approved, nothing is written and nothing is counted. A pending
    removal and a pending addition of one edge in one request: the one that is already so is approved and the other is skipped
    `RIVAL` (see `RIVAL`; judged on its own next time); of two unrelated ones both are applied.
  - **Audit**: approving emits `link.created` / `link.deleted` / `link.updated` per link with the ids `LinkRoutes` emits them with, besides
    `suggestion.approved`; `asset.metadata_bulk_updated` and `asset.metadata_updated` only for metadata.
  - **Closure**: `closeSuggestionsOfDatabase` covers the target's database as well as the source's; what remains of a link whose other
    end is gone is listed closed, with a null `target` and the remembered `suggestedTargetPath`.
- **A service account never decides**: `requireHumanDecider` runs first in the service, for whoever calls and before anything is read or the
  request is judged, so a service account calling the service gets `403` even for a request that is a `400` for a person. The route decodes
  the body before the service runs, so a body that cannot be decoded is a `400` for whoever sent it. Over HTTP only people arrive (no
  route a key can reach calls it).
- **What was rejected stays refused, until a person approves it** (or reopens that row: its own rejection then no longer stands,
  while every other rejection of the same content does). `suggest()` compares each fact with the REJECTED rows of the same asset
  and fact (`subject`; a reference to Toadie to add by the entity its row kept, where both rows kept one of one era, "Reference to Toadie"
  above), of any key, with the same action and value (for a link to add or remove: its transformation, never its note,
  which is words about the link and not part of what was said no to; a key's own pending row with another note is still a
  correction of that row. For a correction of a link the note IS what was proposed and is compared like any text). **Two texts
  are the same when they look the same**: equal after removing U+200C and U+200D, Unicode normalization form C and collapsing every run
  of white space to one space (so a reworded-by-whitespace or re-accented text is no new content). This is ONE SQL definition
  (`lookAlike`, `sameContent` and `standingRejection` in `suggestions/SuggestionMemory.kt`) applied to both sides in the database, for
  the check of a repeat, for the "approved after" test and for the condition `REJECTED_BEFORE`; no Kotlin code compares two texts, the
  check of a repeat gets the answer by the place of the fact in its list. Nothing is stored for it (no column, no migration). The same
  rule makes the pending rows of ANY key that have the content a person rejected `REJECTED_BEFORE`: bulk approval skips them, a list
  shows them with `earlierRejection`, and approving one needs `force` (problem type `rejected-before`) until a person approves that
  content or reopens the rejected suggestion, after which the others are judged on their own again. **The newest decision wins**: a
  rejection no longer counts once a person APPROVED the same content (same asset, fact, action, value) after it, so an agent that asks again is not refused; an
  approval a person edited first (`edited = true`) does not count, because they did not approve that content; of a reference to
  Toadie it counts, because only its note can be edited and the note is no part of the content. A rejection after the
  approval counts again. (Ordered by when decided, by id within one millisecond.) The same content is not stored and comes back in
  `SuggestOutcome.refused` with the newest reason (null when the person gave none) and when it was rejected; other content of that fact is a new suggestion. Order, per fact: what the
  catalog already says wins (nothing stored, the key's pending row withdrawn), then a refusal, then an identical repeat of the key's own
  pending row, then a new row or a replacement. A refusal never touches the key's pending row for that fact: it stays, to be decided in
  its turn. The rejected rows are read after the key's pending rows are locked, so a repeat that waited for a rejection of its own row
  is refused, not taken for unchanged.
- **A database that is deleted closes its pending suggestions**, those whose asset or other end is in it (`closeSuggestionsOfDatabase`,
  inside `DatabaseService.delete`): status OBSOLETE, decided at that moment and by the one who deleted, no reason. Decided rows stay as
  they are. They leave the key's count of waiting suggestions. The rows about the database's own assets are listed no more; a link from another database is listed, closed, with a null `target` and the path it remembers.
- **The mail about waiting suggestions** (`suggestions/SuggestionMail.kt`, `SuggestionMailStore.kt`; `V22`). A person may ask to be written to when suggestions wait: **off until they turn it on, for themselves only** (`PUT /api/v1/users/{id}/suggestion-mail`, `users/UserRoutes.kt`; an administrator is refused like anybody else, a service account never has it, and a deployment that cannot send mail refuses to take it on with `503` and says `mailEnabled: false` in `GET /api/v1/login/options`, which is where the SPA learns it). It goes to every active, not deleted person of any role who chose it, **at most once in 24 hours** (`suggestion_mail_next_at`), and **only when something is news**: a PENDING suggestion first made (`created_at`, which a correction keeps, so a correction is not new) after the last mail (`suggestion_mail_told_until`) that has waited **at least an hour**, so that a run that is still bringing suggestions does not trigger it. What already waits when the choice is turned on is news (`told_until` back to `0`), and turning it off and on again never gets round the 24 hours (`next_at` stays). **The claim comes first**: one statement (`UPDATE ... FROM (SELECT ... FOR UPDATE OF u SKIP LOCKED) ... RETURNING`) finds the next person due, moves their time a day on and marks everything up to now as told; only then is the mail built and sent, outside any transaction, so that instances that share the work never write twice and a crash loses a mail and never doubles it. The claim is given back (`told_until` as it was, next try in an hour, not on every tick; only while it is still the person's last word) **only when it is PROVEN that the server did not take the mail** (`MailNotSentException` from `Mailer.sendOnce`: not reachable, sign-in refused, an explicit refusal of sender, recipient or message); a timeout, a reset or any other failure after the message was handed over keeps the claim and is audited as `suggestion_mail.send_uncertain`, because a lost mail is better than a second one, and a failing QUIT is no failure at all. When what waited is decided before the mail is built, the claim goes back as it was. One person failing never stops the others, and the clock is read for each claim, so the day counts from the person's own mail. A clock that was ahead once cannot silence anybody: a `next_at` more than a day and an hour after now counts as due, and a `told_until` more than an hour after now counts as two settling hours before it. The hour is the tolerance between instances: a claim that another one just made lies slightly ahead of a clock that is a little behind, and must stay a claim. It says how many wait in total and in each of at most 20 databases (the biggest first, then "and N more databases"), the very number the list shows (`SuggestionFilter().conditions(Reach.EVERYTHING)` is the one predicate: a damaged row, a removed asset and a deleted database are out of both), a link to `/suggestions` where the mail settings have a public URL, and why they get it and where to turn it off. **Never a suggested text, an asset name or a key's name**; a database's name loses its control characters (`withoutControls`). The subject has the total only. It is written in the person's language with the Polish forms of "propozycja" (1, 2-4 except 12-14, the rest). The clock is `configureSuggestionMail` (`suggestions.mailTickSeconds`, `SUGGESTION_MAIL_TICK_SECONDS`, 300; `0` leaves it to another instance; the clock runs while mail is off too, and a round asks that before each claim, so a correction or a switch-off counts in the middle of a round). Audit: `user.suggestion_mail_changed`, `suggestion_mail.sent`, `suggestion_mail.send_failed`, `suggestion_mail.send_uncertain` (`observability.md`). `SuggestionMailTest` and `UserSuggestionMailTest` pin it with an injected clock.

## Imports

An import brings a whole snapshot (`connectors/SchemaSnapshot.kt`) from one of two sources and treats both the same:

- **Connection**: a `SchemaConnector` per engine reads the system catalog. It reads structure only, in a read-only session with time limits.
  PostgreSQL spells out indexes and checks as they are now and not as the snapshot has them, so a table dropped meanwhile can fail the
  read. The connector asks about the imported schemas only and starts over, three attempts in all.
  **Versions tested** (December 2026, `MySqlTestImages.kt`, `testing.md` "MySQL and MariaDB versions"): every release upstream still supports.
  MySQL 8.4 LTS, 9.7 LTS and 26.10 (the innovation release; MySQL numbers by year and month since 2026), MariaDB 10.11, 11.4, 11.8, 12.3 (all LTS)
  and 13.1. MySQL 8.0 and MariaDB 10.6 reached their end in 2026 and are no longer tested; the connector still names MySQL 8.0.16 and MariaDB
  10.3 as the oldest that has `CHECK_CONSTRAINTS` (`MySqlConnector.kt`), which nothing proves. The ordinary suite runs MySQL 8.4 and MariaDB
  11.8; `:server:versionTest` runs the rest. No version needed a change of the connector.
- **Document**: the same structure as JSON, over REST or the MCP tool `import_schema`. It speaks for the schemas it contains; with
  `complete` it speaks for the whole database. What it leaves out under a schema it names becomes REMOVED either way; `complete` adds the
  schemas it does not name (`planSync`'s `complete`).

**What an import brings** (`ImportContent`, a parameter of `planSync` and `importDocument` with no default): a connection, the administrator's
document over REST and a `trusted` key's `import_schema` bring `EVERYTHING`. A `write` key's brings the `STRUCTURE`: names, types,
nullability, defaults, allowed values, byte length, row estimate, table type, keys, indexes, checks and foreign keys, but no
comment (schema, table or column) and no `derivedFrom` (table or column), since comments read as descriptions and lineage is a claim
about origin, and those are suggestions for an agent. The document is validated whole all the same. The planner then treats what is
not brought as if the document did not speak of it: an asset that continues a stored one (also a renamed or a restored one) keeps its
stored comment, which is set before anything compares or writes it, so that compare, the CHANGED event, the summary, a preview and the
UPDATE agree; a new asset has none. The stored DERIVED_FROM links of the database, whoever's import declared them, are neither
removed nor reported, columns and their transformation included, so lineage a trusted key, an administrator or a connection declared
stays even when the view no longer reads it; an import that brings everything cleans it up. What the document drops is REMOVED as
always. A document carries no engine ids, so a table it renames is a removal plus a new table: the removed one keeps its metadata, the
new one starts without; only an import over a connection follows a rename. `SyncPlan.leftOut`
counts what the document carried and the catalog lacks (a comment that differs from the stored comment and from the description, a
`derivedFrom` edge nobody has entered); the summary stored with the run keeps its shape, and only `import_schema` answers it.

Steps (`sync/SyncService.kt`): start a run (one per database at a time, a unique index enforces it), wait for the turn (one import at a
time in a process is read, planned and written; a document waits for it before its run starts: `persistence.md` "Sync runs"), read the
source without holding a transaction, then in **one transaction** lock the database, plan (`SyncPlan.kt`, pure) and write (`SyncWrites.kt`), closing the run. A
preview does everything but write. A run that fails changes nothing and says why in one of the `ConnectionProblem` codes; a run
interrupted by a restart is marked failed at the next start.

**Schedule** (`sync/ImportSchedule.kt`, times in `catalog/ImportTimes.kt`): a connection can be imported every so many hours from a start
(`import_anchor_at`), counted on the wall clock of a time zone (`import_time_zone`, an IANA name), so that "every 24 hours from 03:00" is
03:00 all year. The zone is the browser's of whoever sets the time and is stored with the schedule; the JVM's zone is never used, and a
schedule saved without a zone is in UTC. A time the clocks skip happens when they have moved on (02:30 daily is 03:30 on that one day and
02:30 again the next, which is why the start is stored and the next time is not derived from the last), one they repeat happens the
first time it comes, and an hourly schedule has one gap of two hours in autumn. `next_import_at` is the time the schedule waits for; it
is computed in Kotlin (`importTimeAfter`), so a stored zone this JVM no longer knows counts as UTC for that one schedule and stops no
other. A start later than the stored next import was not written by this code, and the next import counts as the start then.

A request that sends the interval and no time keeps the times. One that sends the stored next import or one of the schedule's earlier
times (a form read and sent back, also after the schedule ran) changes nothing and, while the owner is an administrator, takes nothing
over. Any other `nextAt` is a new start, and so is the stored next import itself sent with another zone (the same moment by another clock;
two names of one clock do not count): the zone is taken and checked with it, a zone without a `nextAt` is ignored, the pending retry is
cleared, and the last save wins, as for every field of this PUT, also after somebody else changed the times; the form therefore sends
`nextAt` only when a person edited it. An interval that changes starts one interval from now unless `nextAt` is sent. Each instance looks
for due databases once a minute (`IMPORT_SCHEDULE_TICK_SECONDS`; `0` turns the clock off in that instance), and whoever locks the row first (`FOR UPDATE SKIP LOCKED`) moves `next_import_at` in the same transaction
and has the import. They run one at a time per instance, which leaves the other place to a person's import. Missed times are not made up for, but an
import that found no place or met another one is tried again within minutes, one that was cut off by a restart after 25
(`import_retry_at`; that alone never moves the next time). They run in the name of whoever set the schedule. While that
is an active administrator they can get mail (`ImportNotices.kt`) when an import finds changes and when imports start to fail: counts
and a link, never names of columns. They also get one when a trusted certificate of the connection comes within 30 days of its end
(`CERTIFICATE_WARNING_MILLIS`; the list of databases marks the same, for an administrator): once per certificate, before the import
that would fail on it (not while another certificate of the connection is in its dates and stays so: that is a rotation: the rule assumes that the certificate that stays in its dates is the replacement, and the list's mark yields in the same way), counted as told (`databases.certificate_expiry_noticed`, the fingerprints) only when the mail left **or may have** (the notices go through `Mailer.sendOnce`, as the mail about suggestions does: only a `MailNotSentException`, proof that the server did not take it, is tried again with the next import; an answer that came too late counts as sent, because a notice that comes twice is worse than one that is lost, and the same holds for the notice of a failing import, `import_failure_mailed`) (saving the connection forgets the fingerprints it no longer trusts, so that one that comes back is new; a failure of the notice is logged by its class and never ends the round of imports). Of scheduled
runs that found nothing new only the latest is kept.

**Redis** (`connectors/Redis*.kt`) is read over its own RESP2 client (no driver). A Redis has no schema, so what is catalogued is how its keys
are named: a logical database is a schema (`db0`), a key pattern is a table (`KEY_PATTERN`, `user:{id}`), the fields of a hash or the
root keys of a RedisJSON document are its columns. No value is read, and no key name is kept: only patterns.

- **What is asked, and nothing else**: `AUTH` (where the connection has a password; without one `PING`, or `AUTH <user> ""` for an ACL
  user other than `default`: nothing secret), `INFO server` (version, `redis_mode`: Cluster and Sentinel are refused), `INFO keyspace`, `SELECT`,
  `SCAN` in batches of 500 (never `KEYS`), `TYPE` and `PTTL` of each key scanned, `HRANDFIELD key 200` (no `WITHVALUES`; Redis 6.2 or
  later, an older server leaves the pattern without columns) and `JSON.OBJKEYS key .` of 25 sample keys of each pattern. Nothing of a
  list, set, sorted set or stream is opened (a stream's field names are a backlog item); a string's value is never read. The permission
  list is in `security.md`.
- **The pattern rule** (`RedisKeyPatterns.kt`, pure, with its own tests). A key is cut into parts at `: / |` (and, within a part, at
  `. - _`). A part that is a number is `{id}`, a dashed UUID `{uuid}`, an address `{email}`, a hexadecimal or random-looking token
  `{hash}`, an ISO date or datetime `{date}`, and `{x}` is any other part. A part that is a plain word stays as it is **only when at
  least 20 scanned keys share it in that place under the same pattern so far, and the place is a namespace**: where more than 32
  different words each have 20 keys (128 at the first place, where the namespaces of a shared Redis are), none is kept: a user name, a
  tenant. That is a cliff: the 33rd word of a place makes every word there `{x}`, and what the catalog has under them goes REMOVED
  with its metadata (a test pins it). Fewer than 20 keys, and it is `{x}`, because a name that only one key has may be a person's.
  **Hysteresis**: on a scan that stopped early (and only then) a word that the catalog has as literal at that place stays literal where
  its count scaled to the database (`count * keys in INFO / keys seen`) reaches 20, and counts toward the crowding of the place. A scan
  that saw all the keys does not look at the catalog's patterns at all, which anybody may have entered from a document: else a catalog
  full of guesses would show which names a database has. And a scan that stopped early looks only at the patterns **a CONNECTION import made** (`DatabaseService.knownKeyPatterns`: the import that wrote a pattern's row is the first one of the database that finished at or after it, because a run writes and closes itself in one transaction under the lock of its database, whatever the order in which runs began; it must have succeeded and not been a preview), never at one that a document brought, by an administrator or by a `write` or `trusted` key: so a guess cannot make a scan keep a word and show that a database has keys of that name, whenever it was entered. A pattern that a connection only met again or restored does not become one of its own (the conservative reading: a word that was not made by a scan goes back to `{x}` in a sample, which shows nothing). What cannot be told: a name that alone has 20 keys under a prefix is a
  namespace as far as the keys say. The tree of prefixes the patterns are made of has at most 100,000 nodes; past it a key is `{x}` and
  the scan a sample. Hash tags (`{user1}:cart`) are text, not placeholders. A key that is not valid UTF-8 or longer than 4 KiB is counted as
  `{x}` and never kept, and a key of over 512 characters has its pattern end in `{x}`. A pattern is cut at 400 characters.
- **Field names** are asked for 25 sample keys of each pattern and type, only for a pattern of 20 keys or more, and generalised by the
  same rule (a field that is an address is `{email}`). A name stays only if at least 20 of the sampled keys have it: a pattern of fewer
  keys has no columns, and a hash with one field per key has none. Hash fields are columns of type `string`, JSON keys of type `json`.
  A document with more keys than a reply may hold has no columns.
- **Type and expiry**: the table's `dataType` (`hash (ttl: yes)`, `string (ttl: no)`, `hash+string (ttl: mixed)`) says the Redis types of
  its keys and whether they have a TTL (`PTTL`), steady against a few keys so that a pattern does not change at every import: a type
  is listed when 1 key in 10 has it (the most common always), keys expire (`yes`) when 9 in 10 do, do not (`no`) when 1 in 10 or fewer
  do, and are `mixed` between. **Mixed types are one pattern**, not split: the types are listed together, sorted, with `+`. A module
  type is the name `TYPE` gives, lower case, or `json` for RedisJSON, else `other`. `rowEstimate` is the number of keys; when the scan
  was cut short it is scaled to the logical database's key count (`INFO keyspace`).
- **Limits**: one import scans 100,000 keys or 60 seconds (the field names get as long again, at most 120 s), all databases together,
  and weighs at most 20 MiB of key names as they come (a scan of long names is a sample before it is `TOO_LARGE`). An administrator sets the keys and seconds per connection (`scanMaxKeys` up to
  250,000, `scanMaxSeconds` up to 300; `databases.scan_max_keys` / `scan_max_seconds`, NULL is the default and is what the connection
  shows) because the server's heap is small and other imports wait while one scans. A scan cut by any of them is **sampled**: the run's summary
  says so (`sampled`) and `ConnectorRead.unseen` is `KEEP_ALL`, so **nothing the import did not reach is taken for gone**, no table and
  no column. Fields cut short (time, commands or bytes) are not a sample of the keys and say nothing. A complete scan is
  `KEEP_COLUMNS`: a pattern that is gone is REMOVED with its metadata as always, but columns never are, because the fields are a
  sample and one that it missed is not a field that is gone.
- **The connection**: `username` is the ACL user (`default` for a plain `requirepass`), `databaseName` is `0` (anything else is `400`),
  the password is required unless the administrator says the Redis has none (`noPassword`, below), `schemas` lists the logical databases
  as `db` and a number (`400` otherwise), else every one that has keys, or `db0` of a Redis with none. A database that is named and has
  no keys is there without tables, and what was in it is REMOVED. `AUTH` sends the password as it is, so, as for ClickHouse, it goes only
  to a server whose certificate is checked (`VERIFIED`) or one the administrator named (`passwordToUnverifiedServer`); otherwise the
  import fails with `PASSWORD_WITHHELD` before it connects.
- **A Redis with no password** (`noPassword`; stored as the empty text sealed like a password in `databases.password_enc`, so a row with a host and no ciphertext is unreadable for every engine; `hasPassword` false) is said, never
  inferred: the form has a switch, and a password that is only left out is `400` on create. The connection is checked by what it was
  checked by before, without the password: `PING` (`PONG`) for the default user, then the `INFO server` that every import starts
  with (`redis_version`, a standalone `redis_mode`); another user is signed in with `AUTH user ""`. No password goes out, so a
  passwordless Redis needs neither `VERIFIED` nor the word (`security.md` says what an unchecked server costs). Outcomes:
  `PASSWORD_REQUIRED` (the server asks for a password the connection does not have), `PASSWORD_NOT_SET` (it has none and was given
  one; a plain `ERR` to `AUTH` is told from Redis 5's wrong password by one `PING`; administrators only, others read
  `AUTHENTICATION_FAILED`), `AUTHENTICATION_FAILED` (a wrong password, or a user that is unknown, off or has a password). A Redis in
  protected mode answers a connection from outside with `DENIED`, which is a plain `FAILED`. An edit keeps a stored password unless
  `noPassword` is sent, which removes it and is audited (`passwordRemoved`); a Redis stored without one stays so when it is saved without
  a password (and the word is stored as off), and a password added to it is guarded like any new one.

**Matching** (`SyncMatch.kt`) decides which stored asset an imported one continues; that asset keeps its id, metadata, links and history.
The evidence is the name and the engine's own id of the object (PostgreSQL's oid and column number, ClickHouse's uuid):

| | First | Then | Last |
|---|---|---|---|
| Schema, table | an active one of that name | an active one with that id that kept half of its children; a table also from another schema | a removed one of that name |
| Column | the one with that id, when its table's id is unchanged | an active one of that name | a removed one of that name |

- Tables go by name first because people document "the orders table": after `orders_new` took its place, the documentation belongs to what
  is called `orders` now. Columns go by id first because after `RENAME email TO email_old; ADD email` the old data is in `email_old`.
- A new column that takes the name of one that is gone for good (`id_new` becomes `id`) takes over what was known of that one.
- Documents have no ids, nor do MySQL, MariaDB and the columns of ClickHouse: there a renamed column reads as one removed and one
  added. Ids known from a connection are kept, and forgotten when the connection is pointed at another server, where they would mean
  something else.
- A connection that shows no schema at all, or not every schema it selects, fails the run, and the run names the first one missing: it is
  far more often a missing grant than a dropped schema, and everything in it would be marked REMOVED. Whoever did drop one takes it out
  of the selection.

Limits are in `SchemaLimits`; a database beyond them is refused whole, never cut.

## References to Toadie

Toadie is a sister app whose entities (a service, a `resource` such as a database, a `dataset`) are each addressed by a **blueprint** and an
**identifier**. A person says in Hypatia that a database, schema or table **is the same as** (`SAME`) such an entity, or **is used by**
(`USED_BY`) it, and gets a link that opens the entity in Toadie. **Adding or showing a reference asks nothing of Toadie**: it is two strings, kept as they were
given (both compare without case, as Toadie's own unique index does: `LOWER`, PostgreSQL's fold), and not checked against anything. The two are
always two separate values, never one `blueprint/identifier` string. Where the server reads Toadie (an administrator sets the connection,
`.claude/docs/security.md` "Reading Toadie"), the server keeps a copy of its entities (`.claude/docs/persistence.md` "Toadie copy (V27)") and a reference follows its
entity ("A reference follows its entity" below); the row and the history keep the two strings a person gave.

- **Table:** `asset_toadie_references` (`V17`): asset, kind, blueprint (at most 100 characters, as Toadie's blueprints), identifier (at most
  200, as its entities), note (at most 2,000), who and when. Unique per asset, kind, `LOWER(blueprint)` and `LOWER(identifier)` (`409`; since V27 the names decide this only for a never-found reference, `.claude/docs/persistence.md` "Toadie copy (V27)"); indexed by
  `(LOWER(blueprint), LOWER(identifier))` for the lookup by entity. No provenance: `byAgent` in the answer says that the account that added it (`created_by`) is an agent's; one that a person approved is that person's. No update: remove it and add it again.
- **Where:** on a database, schema or table. A column has none of its own (`400`) and shows those above it. They **add up** on the way down
  as classifications do (they do not replace one another as owners do): `GET /api/v1/assets/{id}/toadie-references` answers the asset's own
  and those of its table, schema and database, each with the asset it is said on and `inherited`.
- **At most 50 of its own** per asset (`409` for the 51st; those shown from above do not count), exact under concurrent writers
  (`.claude/docs/persistence.md` "Locks and cooperating writers"). An asset that an import found gone (REMOVED) cannot be given one (`400`, as for a
  link) and can lose one; it keeps what it had. A database that leaves the catalog takes its references with it.
- **History:** `REFERENCE_ADDED` and `REFERENCE_REMOVED` on the asset, with `kind`, `blueprint` and `identifier` as a person typed them, in the transaction of the change; a
  `REFERENCE_REMOVED` keeps the note that went with it (`.claude/docs/persistence.md`, the exception for notes). A
  reference is not metadata: it does not move the asset's revision. An import never touches one.
- **The address:** the connection's `browserUrl`, optional and set by an administrator (`catalog/ToadieBrowserUrl.kt` is its shape), is where
  links into Toadie start; `GET /api/v1/toadie` hands it to the SPA (null when unset), beside `reading`, the state of the copy. References are read and written whether or not it is set; only the
  SPA hides its card. Toadie's two public entity addresses, `/entities/<blueprint>/<identifier>` and `/entities/view?blueprint=&identifier=`,
  are built and taken apart in the browser (`web/src/utils/toadieLinks.ts`, ported from Toadie's `entityLinks.ts`).
- **The page Toadie opens** (R2): `GET /api/v1/toadie-references?blueprint=&identifier=` answers which assets are said to be the same as, or
  used by, one entity: only where the reference is said (nothing below it), both keys compared without case through `lower` (the
  index `idx_asset_toadie_references_entity`), `SAME` before `USED_BY`, then by path, REMOVED assets included and marked, each asset
  read as the asset list reads it (`assets()`, for the whole page at once: classifications and the owner, own or inherited). No match is
  an empty page, never `404`; the keys are two values and never `blueprint/identifier` (`.claude/docs/list-endpoints.md`). The answer
  also says what the copy knows of the entity asked about (`entity`: its title and state, linked or not). The SPA page is
  `/toadie/:blueprint/:identifier`, **a public, stable address**: Toadie shows it on its own entity pages as a calculated property
  (`<hypatia>/toadie/<blueprint>/` and the identifier percent-encoded as one path segment, `| @uri` in its blueprint), so renaming it breaks
  every one of them. (An entity called `.` or `..` has no such address: a browser folds the path before anybody sees it.) It is pinned on the route in `web/src/App.tsx`, described in `.claude/docs/web/toadie.md` "The page Toadie opens" and guarded by
  `e2e/tests/toadie-entity.spec.ts`.
- **A reference follows its entity** (`catalog/ToadieReferenceCopy.kt`). Once it is found to mean one, everything that shows or finds it
  goes by the last blueprint and identifier Hypatia knew for that entity, **also where the server has stopped reading Toadie**: a
  typed name may by then be another entity's. A reference never found goes by the typed names. Where Toadie is read it also has the
  entity's `title` (null when the copy has none) and `toadieState`: `CURRENT`; `GONE` (with `goneSince` where the copy still has the
  entity; none for a set-aside one, which is one whose entity cannot be told, after an accepted reading or because the asset already
  has that entity, and keeps the last `title` Hypatia knew); `UNKNOWN` (Toadie has been read and has no such entity); `NOT_READ` (not read since the reference was entered, so
  nothing is said of its names). Where it is not read, every reference is `NOT_READ`, without a title. How an id is found, kept and lost:
  `.claude/docs/persistence.md` "Toadie copy (V27)".
  - **Creating** takes the id of the entity the copy has for the names (exact spelling first, then without case, lowest id); no match,
    or a reading that is held back, leaves no id, and a later reading gives it. A person is never refused for an entity the copy does
    not have: Toadie may be ahead of it. An agent is, and never writes or removes a reference to a team or a person ([integration-api.md](integration-api.md) "Adding and removing references to Toadie"). While a publish writes references it waits, and is a `409` if that takes too long
    (`.claude/docs/persistence.md` "Locks and cooperating writers").
  - **The same reference** (`409`) is judged by the entity's id where the names find one, else by names: the typed ones of a never-found
    reference, the current ones of a found one, none of one whose entity is gone or that is set aside. So an asset may refer to a
    renamed entity and to the one that took its old name, and to a new entity under the name of one that is gone.
  - **Finding by names** (the page Toadie opens, `toadieSameAs`, `toadieUsedBy`) is by those names, over the one entity still there
    under them (the exact spelling first): a renamed entity is no longer found by its old name. A gone or set-aside reference is found by
    its last names only while no entity that is still there has them, so an entity that took a name over does not get the other's
    assets. `IS NULL` and the `toadieReference` filter ask nothing of names and count every reference.
- **Searching the entities:** `GET /api/v1/toadie/entities?q=&blueprint=` (`toadie/ToadieSearch.kt`), for picking the entity of a
  reference: those still in Toadie whose title, identifier or blueprint holds the text without case and diacritics, the text itself first,
  then its start, then the rest, at most 20 with `truncated`; `copyRead` false where there is nothing to search. Every blueprint the copy
  has, teams (`_team`) included: a team that uses a table is something a person says, and typing one was always possible. No tool offers
  it to a key.
- **Who uses it, according to Toadie** (`catalog/ToadieUsage.kt`, the one home of the rule). An entity U **uses** an entity E when the
  copy has a relation from U to E whose name is one of the connection's `usageRelations`, U is still in Toadie and U is not E. The names
  are compared exactly; an administrator chooses them (0 to 20, `uses`, `produces_datasets` and `consumes_datasets` to begin with), any
  name may be typed, `GET /api/v1/toadie/relations` offers those of the copy with their counts, and a change counts at once, without a
  new reading. It is **worked out when it is read** and never stored on an asset: no history line, no revision, no lock. Only `SAME`
  references have users, and there is no second hop (a service that uses a dataset stored in the resource is not a user of the resource).
  A failed or held reading changes nothing here: the last good copy counts.
  - **Beside a reference** (`usedBy`, `usedByTotal` of every `ToadieReferenceResponse`): one line for each user, with all its chosen
    relation names, its title and its teams; at most 50 lines, by title (else identifier) and then id, at most 10 teams each. A team is
    an identifier; its title is that of the `_team` entity of that exact identifier, where Toadie still has one. `usedByTotal` is `0`
    when Toadie names nobody and **null when nothing is known**: a `USED_BY` reference (the person said who uses the asset itself), a
    state other than `CURRENT` (so also where Toadie is not read), or no relation chosen. One statement serves all references of an answer.
    It is not the only statement of the answer, so a read of references (and of the assets found by a reference) sees **one
    snapshot** (`REPEATABLE READ`, read only): a publish that committed between two of its statements would otherwise say `0` users
    of an entity it has just marked gone, or, after a Toadie that went back was accepted, the users of another entity under that id.
  - **In the query language**, the list `toadieUsers` ([query-language.md](query-language.md)): the users of what the `SAME` references in
    effect mean, by the reference's id alone, so a reference that has none yet (never found, which the card may already show as
    `CURRENT` by its names until the next reading) adds nothing. Empty where Toadie is not read.
  - **Cost**, measured with 10,000 entities, 100,000 relations and 5,000 references over 600,000 assets: the references of a table with 52
    of them and 2,539 user lines in 34 ms; `'...' IN x.toadieUsers` over databases 50 ms, tables 69 ms, columns 280 ms (23,000 found),
    and `CONTAINS` over columns 360 ms (61,000 found). What grows is mostly the answer (a query of all 570,000 columns takes 1.6 s without
    any condition). A key whose reach hides databases pays for judging each reference: half as much
    again when measured (510 ms, with half of 30 databases seen, for that `CONTAINS`, which such a key is refused now).
- **Code:** `catalog/ToadieReferences.kt` (the contract's shapes and validation), `ToadieReferenceService.kt`, `ToadieReferenceWrites.kt`, `ToadieReferenceRoutes.kt`, `ToadieReferenceCopy.kt`, `ToadieUsage.kt`; `toadie/ToadieRoutes.kt` and `ToadieSearch.kt` for `/api/v1/toadie`.
- **Why no owner follows** (`catalog/ToadieReferenceTeams.kt`). A `SAME` reference says which teams its entity names (`teams`, at most
  10, by title, else identifier), each with the owner tied to the `_team` entity of exactly that identifier that is still there (the
  lowest id of two), or none, and whether there is such an entity at all (`inToadie`; no owner can be tied to a team without one). By
  the reference's id alone: one that no reading has given its entity yet names none, and nothing is said where the entity is gone or
  Toadie is not read. The card judges each asset that says references by all of them together: several teams between them, or one team
  that is not in Toadie or is tied to no owner, and it says so; one team with an owner adds nothing.
- **In effect, and finding by them.** What the card shows is what a reference to Toadie is **in effect** for an asset: its own and those of its
  table, schema and database (they add up; nothing below counts, and a column has none of its own). The list and the graph filter by it with
  `toadieReference` (`ANY`, `SAME`, `USED_BY`, or `NONE`: nothing in effect, own or above; in the SPA the "Linked to Toadie" select of the filter panel, drawn where Toadie has an address and wherever the filter is in force, `.claude/docs/web/filters-in-the-address.md`), and the query language reads it as the two lists
  `toadieSameAs` and `toadieUsedBy` of a database, schema, table and column (each item `blueprint`, one space, `identifier`: neither can
  hold a space, and an identifier can hold a slash, so a text joined by anything else would be ambiguous; both compare without case, as
  everything else about a reference does), and `toadieUsers` for those who use what is the same ("Who uses it" above). One definition
  in SQL, `toadieReferenced` and `toadieUsed` (`catalog/ToadieReferenceConditions.kt`), in the
  hashed form of `classified`: the ids that carry a reference are fetched once and the assets are tested against them (measured with
  200,000 columns and 4,800 references: the page and the count of every value, also `NONE`, in 15 to 130 ms, the graph in 10 to 30 ms, no new
  index; a text comparison joins the entity of each reference for its current names). A reference stays on an asset that left its database, so a REMOVED table is found by its own and its schema's. An agent
  reads the references in effect for one asset in `get_asset` ([integration-api.md](integration-api.md) "References to Toadie in an answer", with what is left out) and writes them with tools of their own (the REST routes are a person's); it may use the three lists in `run_query`, which
  returns assets and never the references themselves.

## A damaged row

Somebody with a console can overwrite what Hypatia reads as a closed vocabulary. The catalog then answers as if the row were not there,
and never fails (`.claude/docs/persistence.md` "A damaged row"):

- A database whose engine or TLS mode is none of ours is left out of lists, searches, the graph, the lineage read, the query language, the overview and
  the MCP tools, with its assets; a link with one end in it is left out of the other end's links and counts. Its page is a `404`, a change
  a `409`, and deleting it works. What names one of its assets by id (a metadata edit, a bulk edit, a reference, a link, a forced
  approval) is a `404` (an approval of a suggestion about it is skipped as `ASSET_REMOVED`, and `force` does not pass it).
- An asset's origin or table type, a link's transformation, a key's kind (omitted) or a classification's category (the classification is
  left out) that is damaged is read as not set. A suggestion, an import run or a history event with a damaged name is left out of its list
  and its total; a person can still reject a suggestion that is left out. The count of assets of an owner or a classification is of
  what is listed, but deleting one counts every asset: a count of 0 can still be a `409`.

## Positions on the graph

Where a person put the boxes of the graph (`graph_positions`, V40; `catalog/GraphPositions.kt`; `GET`, `POST` and `DELETE
/api/v1/graph/positions`). **It is not metadata**: it says nothing about an asset, only how one person looks at it. So it takes no lock
on a database, leaves no history, moves no revision, is no audit event and no integration key reaches it.

- One position for each person, level and asset, in whole pixels, in the picture of the asset's own database at that level. The database
  is read from the asset. Nobody else reads it, and nothing shares it.
- At most 500 in one save and 5,000 kept by one person at one level: it grows with what was arranged by hand, not with the catalog. The
  last write wins, box by box.
- A renamed asset keeps its id and so its position. A REMOVED asset keeps its row, and is where it was when it returns.
- A read shows only those of databases in the catalog.
- A reset forgets the caller's positions of the named databases at one level, boxes that are not shown included.
- Deleting a database takes everybody's positions of it, and deleting an account takes its own (`persistence.md` "Locks and
  cooperating writers" has what a save does that crosses either).

## Locks

- An import, and an update or deletion of a database, lock its `databases` row `FOR UPDATE`.
- While an import runs, the database can neither be deleted nor be pointed at another server (`409`): what is read from the old one would
  come back with the old numbers.
- Everything else that writes to assets, their links, their references, the decisions about their results or the answers which owner counts locks the rows of the databases involved (taking a decision back: the result's alone) `FOR SHARE`, in id order
  (`shareDatabasesOf`). So metadata edits run side by side but never interleave with an import of that database.
- None of these, nor the save or deletion of a database, waits for that row for long: after about 5 seconds, or up to twice that behind somebody else who waits
  for it, it changes nothing and answers
  `409` `urn:hypatia:database-busy` naming the database (`persistence.md` "Locks and cooperating writers"). An import itself waits.
- Locked ids are re-read after the lock: what was read before it may be gone.
- An import settles which links are active, and a deleted database takes its links along, also where the other end is in a database
  they did not lock. Both first take one advisory lock (`lockCrossDatabaseLinks`), after their database's row.

Metadata edits also carry a **revision**. The UI sends the one it showed and a stale one is a `409`, so two people never overwrite each
other silently. Bulk edits and agents add and remove instead of replacing, so they need none.

## History

`asset_events` gets one row per asset and change, in the transaction of the change: who, when, whether an agent, and the fields with
their old and new values. Long text is recorded as changed, without its content; the one exception is the note of a changed
or removed link, kept in full (`persistence.md` "Event tables"). An asset's first import is not an event, and an import
that changes nothing writes none. What happened to a whole table or schema (removed, restored, moved) is one event on it, not one on each
thing in it. A foreign key or a view's source that comes or goes is a change of the table that declares it. Deleting a database leaves
a line at the other end of the links people and agents had drawn to it, and at a result whose decision went with its source.

Imports as a whole are in `sync_runs` with a summary and the first 1,000 changes.

## Adding an engine

1. Add it to `DatabaseEngine` and a connector implementing `SchemaConnector`, registered in `infra/db/Database.kt`. Reuse `ReadCounter`
   for the limits and map failures to `ConnectionProblem`; a driver's own message may hold credentials and is never passed on.
2. Teach `TypeFacts` its types.
3. The contract's enum, the UI's label in both languages, and an icon.
4. Tests against the real engine where a container exists, else against its protocol.
