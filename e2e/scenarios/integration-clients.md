# Integration clients, the MCP key lifecycle and what a key reaches

- **Spec**: [tests/integration-clients.spec.ts](../tests/integration-clients.spec.ts)
- **Actors**: the seed administrator, one disposable regular user and the keys the journeys create
- **Owns**: per journey one uniquely named integration client, revoked before completion; the first
  journey's disposable user, deleted before completion; the second journey's two databases
  (`e2e-reach-seen-…`, `e2e-reach-hidden-…`), each with a source schema of its own, deleted before
  completion; seeded accounts and the rest of the catalog are read only

## Scenario: an administrator creates a client whose key speaks MCP, non-admin access is hidden, and revoking rejects the key

1. The administrator creates a disposable regular user, then opens **Integration clients**,
   creates a uniquely named client, and chooses the **Write, with approval** scope in the create form's Scope
   select before submitting (the select also offers **Read** and **Write, without approval**).
   - *Expected*: the create response is `201` and its client carries `scope: "write"`; the
     returned key has the `hypatia_int_` prefix and the one-time panel reveals that same key only
     after **Show password** is used.
   - At a 390px viewport, the full key wraps inside its display and both reveal and copy
     controls remain in the viewport.
2. The journey sends the MCP `tools/list` request to `POST /integration/mcp` with the new key.
   - *Expected*: `200`, and the tool list holds both a read tool (`search_assets`) and a write tool
     (`annotate_assets`).
3. The disposable regular user signs in.
   - *Expected*: **Integration clients** is absent from navigation and a direct visit to
     `/integration-clients` redirects to the Overview.
4. The administrator returns, opens the final list page containing the newly created client
   (its row shows the **Write, with approval** Scope column badge), presses the **Revoke** button of its row (no menu
   first) and confirms **Revoke** in the dialog.
   - *Expected*: before revoking, the row has a "Suggestions of the API key …" link beside **Revoke**; revocation returns `204`
     and the row has no **Revoke** button any more but still has that link; following it opens Suggestions with the key as the filter
     ("Stop filtering by …"); replaying the same MCP request with that key returns `401`.
5. Cleanup deletes the disposable user. A `finally` cleanup also revokes the client and deletes
   the user if an earlier assertion fails; already-revoked/missing responses are accepted.

## Scenario: an administrator limits a key to one of two databases and then changes what the same key sees and changes

1. Two databases are catalogued and imported, and through the API a column of the first
   (`orders.total`) is recorded as derived from a column of the second (`order_items.unit_price`).
2. The administrator opens **Integration clients**, names a key, chooses **Only the chosen
   databases** under **Sees**, picks the first database and adds the client (the scope stays **Read**).
   - *Expected*: `201`, the client sees the first database only, and its row says "Sees 1".
3. The key asks over MCP which databases there are, reads the first one's column, reads the second
   one's column, reads a column of a database that does not exist, and tries to write a description.
   - *Expected*: one database is listed; the column says `linksOutside: 1`, lists no link and
     nowhere names the second database; the second database's column and the made-up one are refused
     with `NOT_FOUND` in the same words; the write is `FORBIDDEN` (a read key).
4. The administrator presses **Edit** on the row, chooses **Write, with approval**, then **Only the
   chosen databases** under **Changes** with none chosen, and saves.
   - *Expected*: the dialog says the key changes nothing; `204`; the row says "Sees 1, changes nothing".
5. The same key writes to the first database's column.
   - *Expected*: `FORBIDDEN`, naming the path and saying the key sees it but may not change it; the
     second database is still `NOT_FOUND`.
6. The administrator edits again: the second database is added under **Sees**, the first is chosen
   under **Changes**.
   - *Expected*: `204`; the row says "Sees 2, changes 1".
7. The same key lists the databases, reads the first column and writes to both columns.
   - *Expected*: both databases are listed; the link now shows both ends and there is no
     `linksOutside`; the write to the first is `mode: "suggested"`, the write to the second
     `FORBIDDEN`.
8. The administrator opens **Edit**; meanwhile the key's access is changed through the API (the first
   database only, everything it sees). The administrator chooses **Write, without approval** and
   saves.
   - *Expected*: `409`; the dialog says the key's access changed meanwhile and now shows it as it
     is: **Write, with approval**, the first database only, **Everything it sees**.
9. The administrator chooses **Write, without approval** again and saves.
   - *Expected*: `204`; the row says "Sees 1, changes 1"; the same key lists one database, its write
     to the first column is `mode: "applied"`, and the second database's column is `NOT_FOUND` again.
10. Cleanup (in `finally`) revokes the client, deletes both databases and drops both source schemas.

## Not covered here (and why)

- `import_schema` for a limited key, and the database it adds to the key's lists: not driven by this
  journey.
- Every tool against hidden data, the order of the refusals and the audit events: the server tests
  (`McpReachTest`, `IntegrationClientTest`) own them.
