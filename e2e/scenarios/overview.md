# The overview

- **Spec**: [tests/overview.spec.ts](../tests/overview.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database (`e2e-overview-…`) and one throwaway classification
  applied to one of its tables, removed in `finally`. The workspace-wide figures are read, never pinned.

## Scenario: the overview's figures lead to the lists they count, filtered to what they count

1. The administrator opens the Overview.
   - *Expected*: the tiles lead to Databases, the Explorer, Tables, Columns (both with `?filters=none`, so they open unfiltered), the Graph and Duplicates (also `?filters=none`); the annotation
     progress is shown; **Classifications in use** lists the new classification and not an unused seeded one.
2. They read the classification's row: one table, six columns (the table's own classification reaches its columns).
3. They click the table count.
   - *Expected*: the Tables list opens with exactly that many rows, the table among them, and one active filter; the address holds the classification's key (`?classification=…`), so it can be sent.
4. They return and click the column count.
   - *Expected*: the Columns list opens with exactly that many rows, including the inherited ones, each placed in the
     table.
