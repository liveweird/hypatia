# Integration clients and the MCP key lifecycle

- **Spec**: [tests/integration-clients.spec.ts](../tests/integration-clients.spec.ts)
- **Actors**: the seed administrator and one disposable regular user
- **Owns**: one uniquely named integration client, revoked before completion, and one disposable
  user, deleted before completion; seeded accounts and catalog data are read only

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
