# The query language

A read-only subset of openCypher over the catalog's metadata. It answers questions filters cannot: which tables contain a column like
this, what refers to that, where personal data flows. Code: `query/`. The UI builds its reference from `GET /api/v1/query/vocabulary`, and
agents get the same through the tool `describe_query_language`.

```cypher
MATCH (t:Table)-[:HAS]->(c:Column)
WHERE c.name =~ '(?i).*email.*' AND NOT c.classifications STARTS WITH 'gdpr'
RETURN t
LIMIT 100
```

## Grammar

```
query      = { MATCH pattern {"," pattern} [WHERE condition] } RETURN ["DISTINCT"] ("*" | variable {"," variable}) [LIMIT n]
pattern    = node { relationship node }
node       = "(" [variable] [":" Label {"|" Label}] ["{" property ":" literal {"," …} "}"] ")"
relationship = "-[" [variable] [":" TYPE {"|" TYPE}] ["*" [min] [".." [max]]] "]-" with "<" or ">" for a direction
condition  = AND, OR, NOT, parentheses, comparisons, EXISTS { [MATCH] pattern {"," pattern} [WHERE condition] }
comparison = operand (= <> < <= > >= =~ CONTAINS "STARTS WITH" "ENDS WITH" IN) operand
           | operand IS [NOT] NULL | boolean property
```

- **RETURN** gives whole assets, never properties. `*` returns the named nodes (and needs one); `DISTINCT` is accepted and changes nothing, because a result is a set anyway.
- **Labels**: `Database`, `Schema`, `Table`, `Column`. **Types**: `HAS` (one level down), `REFERENCES`, `DERIVED_FROM`, `DUPLICATES`
  (no direction: an arrow on it changes nothing). Case does not matter for either, nor for keywords.
- **Properties** are exact. A label that is left out is inferred from the relationships; a property only some of the possible labels have
  is null on the others.
- `owner` is the key of the owner in effect (the asset's own, else the one Toadie's team gives it, else the same of its table, schema or
  database, the nearest first; a column has its table's), `ownOwner` the key of the one put on it and `toadieOwner` the key of the one
  Toadie gives the asset itself, also where it has one of its own ([catalog-model.md](catalog-model.md) "Owners"; neither on a column).
  All are text, null when there is none. As a classification's, a key no owner has is a typo (`UNKNOWN_VALUE`) in
  `=`, `<>`, `IN` and a node's `{owner: …}`, not in a range (`<`, `>=`, …), `STARTS WITH` or `=~`. The vocabulary lists the live keys as the `values` of all three, for the
  editor's completion and the query builder (up to 500, as the owners are); `describe_query_language` leaves them out.
- `classifications` holds the effective keys, `ownClassifications` the asset's own, `allowedValues` what an enumeration
  allows (of a long one, only the part that is kept). On a list, `'x' IN list` asks for one, a text operator
  asks whether any item fits, and `IS NULL` whether it is empty. **Both lists of classifications, like the three of Toadie below, are
  compared with a text written out in quotes only**, never with another property (`c.name IN c.classifications` and
  `c.classifications CONTAINS c.name` are a `TYPE_MISMATCH`): their carriers are looked up once for a query, and against a property
  they would be looked up again for every row (`checkWrittenOut`).
- `toadieSameAs` and `toadieUsedBy` hold the references to Toadie in effect (the asset's own and those of its table, schema and database,
  as the card on its page shows them: [catalog-model.md](catalog-model.md) "References to Toadie"). A text comparison is over the names
  each reference goes by, and leaves out a reference to a gone entity whose name another has taken ("A reference follows its entity"
  there). An item is `blueprint`, one space and
  `identifier`, as in `'service checkout' IN t.toadieUsedBy`: an entity is two values, an identifier may hold a slash, and neither value can
  hold a space, so no other joining text is unambiguous. **Every comparison of the lists of Toadie, `toadieUsers` below included, ignores case**, as the catalog compares a
  reference, but by two folds: `IN`, `CONTAINS`, `STARTS WITH` and `ENDS WITH` through `LOWER` in PostgreSQL on both sides (never a fold in
  Kotlin), and `=~` (which needs no `(?i)`) through the regular expression engine's own, the operator `~*`. They differ for a few letters
  (a capital `İ`, a final `ς`), so a pattern may match what `IN` does not and the other way round. As the classifications, they are
  compared with a written-out text only (besides, an item is `blueprint identifier`, so no property could equal or contain it). The rest
  behaves as the lists of classifications too: `IS NULL` is empty, a text operator asks whether any item fits, and the items are open
  (no `UNKNOWN_VALUE`). An agent may use them in `run_query`, where they hold no teams ("What a key's query leaves out"); the answer is assets, never the references.
- `toadieUsers` holds the entities that use, by Toadie's own relations, what the `SAME` references in effect mean
  ([catalog-model.md](catalog-model.md) "References to Toadie", "Who uses it"), empty while Toadie is not read. Its items and comparisons
  are those of the two lists above. `MATCH (d:Database) WHERE 'service checkout' IN d.toadieUsers RETURN d` asks which databases the
  checkout service uses. `toadieUsedBy` is what a person said here; `toadieUsers` is what Toadie says.
- Text comparison is exact (except on the three lists of Toadie above). `=~` matches the whole text with a PostgreSQL regular expression; a leading `(?i)` ignores case.
- **Table-level links**: between two tables, `REFERENCES`, `DERIVED_FROM` and `DUPLICATES` mean the table's own link or any of its
  columns'. With a table at one end and a column at the other, the table stands for its own columns: `(t:Table)-[:REFERENCES]->(c:Column)`
  finds the tables with a foreign key to `c`.
- A chain (`*1..3`) goes up to 10 steps; `*` alone means 1 to 10.
- Like in Cypher, a comparison with null is neither true nor false, and `NOT` keeps it so. Unlike in Cypher, two relationships of a
  pattern may match the same link.
- The result is a set of assets: every asset any returned variable can stand for, once, ordered by path. REMOVED assets are not matched.

Left out, with a diagnostic that says so: `OPTIONAL MATCH`, `WITH`, `ORDER BY`, aggregation, functions, parameters, returning properties,
path variables, writing of any kind.

## How it runs

Lexer (`QueryLexer.kt`), parser (`QueryParser.kt`, `PatternParser.kt`, `ExpressionParser.kt`; the tree is `QueryAst.kt`), binder (`QueryBinder.kt`: labels, properties, types, connectivity), then one SQL statement
(`QuerySql.kt`) in a read-only transaction. **Every literal is a bound parameter.** SQL identifiers come from the vocabulary in code,
never from the text.

A relationship of variable length is a bounded recursive walk. Over columns each round asks the indexes for the links of the assets
it has reached (one lookup per asset and direction, in a `LATERAL`); over tables, which stand for the links of all their columns, it
joins the links once per round, because a few rounds already reach a large part of the catalog (`QuerySql.kt`, `source`).

Limits: 2,000 characters, 32 node patterns, 32 variables, conditions nested 64 deep, 5 seconds (`TIMEOUT`), the temporary disk space the database gives a query (`TOO_MUCH_SPACE`; [persistence.md](persistence.md) "Temporary files"), 4 queries at a time and 2 of them for one person or agent (`QuerySlots`; more is a `429`).

Two patterns must be connected, by a shared variable or by an equality between their properties in `WHERE`. Otherwise every match of one
would pair with every match of the other.

## A key that does not see a database

An integration key may see only chosen databases ([integration-api.md](integration-api.md) "What a key reaches"); `run_query` then
answers it **as if the others did not exist** (`QuerySql.kt`; people, the graph and saved queries are not limited, and their statements
have the same text as without any of this):

- **Every node**, named or not, inside an `EXISTS` or not, has to be in a database the key sees. `HAS` compares two such nodes, and a
  single link joins two of them, so a link into another database is no link, between columns and between tables alike.
- **A chain** goes on only to assets the key sees: nothing is reached through a hidden one.
- **Every text operator** (`=~`, `CONTAINS`, `STARTS WITH`, `ENDS WITH`), and every condition on `allowedValues`, is asked only of rows
  the key sees, inside a `CASE` (`askedOfSeen`). PostgreSQL would otherwise ask a condition that it takes for cheap before it looked at
  the row's database, and the planner would try a pattern on its statistics of the column: the time of a regular expression that
  backtracks would tell what a hidden name holds, and the cast of a damaged list of values would fail the query. The same is done where
  a list is looked through beyond the rows asked about: each reference to Toadie says itself whether it is of a seen asset (also the one
  through which `toadieUsers` is reached), and a pattern
  over classification keys is matched once a key in the registry alone, not once for every asset that carries it.
- `=`, `<>`, ranges, `IN` and `IS NULL` of a plain value stay bare, so that indexes and hash joins still serve them: they cannot fail
  and take next to the same time whatever a row holds.
- Totals and pages are of what is left. **Diagnostics** name nothing of a database: labels, properties and their fixed values are the
  language's, and classification and owner keys are the registries', which every key reads whole.

What stays is time, and with it `TIMEOUT`, which is an error: a query can take longer the more a hidden database holds. With a
classification key or a reference written out, all its carriers are read, so the time may grow with how many hidden assets carry it;
and an exact value that somebody guesses may cost a little more the more often it occurs there, since the indexes and the planner's
statistics are over the whole catalog. No answer and no total depends on a hidden database.

## What a key's query leaves out

An integration key is told of no team and no person of Toadie ([integration-api.md](integration-api.md) "References to Toadie in an answer"), so
for every key, also one that sees every database, `toadieSameAs`, `toadieUsedBy` and `toadieUsers` hold no item whose blueprint is `_team` or
`_user`, by the name the entity has now, and `toadieUsers` nobody who uses a team. The lists read as if such references were not there: `IS NULL` holds where
there is nothing else. A text operator is asked of no such item (`told`, a `CASE`), so that the time of a pattern tells nothing of its name.
A reach cannot say this, since a key that sees everything has the reach of a person: `QueryService.run` and `evaluate` take `teams`, without a default.

**A key that does not see every database searches `toadieUsers` by a whole name only.** `get_asset` tells it how many use an asset and
not who, since an entity of Toadie that uses another may stand for a database it does not see; a part or a pattern would spell the
names out, letter by letter. So `CONTAINS`, `STARTS WITH`, `ENDS WITH` and `=~` on that list are the diagnostic `UNSUPPORTED`, wherever
they stand in the query, `EXISTS`, `NOT` and chains included, and the message says to write `'service checkout' IN t.toadieUsers`.
`IN` a whole name, `IS NULL` and `IS NOT NULL` stay. The binder judges it (`QueryBinder.checkStringOp`) by the reach and the text of
the query alone, so the refusal tells nothing of the data. **It does not keep a name secret from such a key**: a whole name that the
key guesses is still confirmed, and a query holds several guesses. People, a key that sees every database, and `toadieSameAs` and
`toadieUsedBy` (said in the asset's own database, which `get_asset` shows) are searched as ever.

`QUERY_SYNTAX` tells the agent.

## Diagnostics

A refused query is a `400` problem with `diagnostics`: a code (`QueryCode`), a message and the place in the text. `POST …/query/check`
returns the same without running anything; the editor underlines with it. Messages suggest the closest known name.

A query that runs out of time is the diagnostic `TIMEOUT`. A regular expression PostgreSQL refuses is `INVALID_REGEX`, found before the
query runs.

## Saved queries

Named, PRIVATE or PUBLIC (`saved_queries`). Others' private ones do not exist for anybody else, and only the creator changes one. The text
must parse when it is saved; whether its classification keys still exist is judged when it runs.

## Extending it

A property is one entry in `QueryVocabulary.kt` (name, type, description, SQL over the asset's alias); binder, SQL, reference, completion
and MCP follow from it. Anything in the grammar starts in `QueryAst.kt` and needs a parser test, a binder test and a result test.
