# The lineage method's trial

Material for trying the method of `describe_lineage_method`: a sample database, a made-up application in two versions, what a careful
reader finds in each, and what the catalog holds after each run is approved. No data values and no line numbers anywhere in a note.

| File | What it is |
|---|---|
| `schema.json` | The sample database as a schema document (`POST /api/v1/databases/{id}/schema-document`), schemas `sales` and `reporting` |
| `app-v1/`, `app-v2/` | The application `shop-api` at the first and the second run |
| `findings-v1.json`, `findings-v2.json` | What a reader of that version finds |
| `expected-v1.json`, `expected-v2.json` | The `DERIVED_FROM` links after that run's approval, and what the run did |

Every path is `schema.table.column`; the test puts the database's name in front. In these files `result` is the column written (the
link's `source`) and `source` is the origin, the column the value came from (the link's `target`).

## findings-v*.json

- `application`: the name that goes into every note.
- `findings`: `result`, `source`, `transformation`, `meaning` (the note's first sentence), `file` (from the application's root) and
  `function` (the one that stores the value). Two entries with the same `result` and `source` are one link found in two places; its note
  names both, in the order they stand here.
- `unsure`: `result`, `source`, `why`, `file`, `function`. Left out of the links and named to the user.
- `notRead`: `what`, `why`. Code the reader did not see.
- `notInCatalog`: as a finding, with a `result` the sample database does not have.

## expected-v*.json

- `application`, and `links`: `result`, `source`, `transformation`, `note`, the note whole and in its exact form.

In `expected-v1.json` only:

- `byPerson`: `result`, `source`, `transformation`, `note`. A link a person entered, which the test enters before run 1. The code makes
  the same flow, so the run adds the application's line below the person's words with `update_links`; `links` holds the joined note.
- `rejected`: `result`, `source`, `reason`. The suggestion the person rejects in run 1.

In `expected-v2.json` only, each but the first a list of `result` and `source`:

- `renamedFiles`: `from`, `to`. The content is the same, so only the notes that name the file change.
- `new`: links added by run 2.
- `corrected`: links whose note or transformation changes, under the same id.
- `removed`: links the code no longer makes.
- `skipped`: not sent because another key has something waiting about the result column. The test makes that suggestion before run 2.
- `notSentAgain`: what the person rejected and the code still makes in the same way.
