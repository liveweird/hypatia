# Agents and references to Toadie

- **Spec**: [tests/toadie-agents.spec.ts](../tests/toadie-agents.spec.ts)
- **Actors**: an agent with an integration key, the seed administrator
- **Needs**: the stand-in Toadie (`compose.toadie.yaml`); without it, the journeys are skipped locally and fail under `CI`.
- **Owns** (exclusive server-side state), per journey: one throwaway database (`e2e-agentref-…`, `e2e-agentref-now-…`) with a source
  schema of its own, one key, one owner (key `e2e-own-agentref-…`) and a team of the stand-in Toadie (identifier `e2e-agentref-…`) with
  an entity of that team; the key is revoked and the rest removed in `finally`.

## Scenario: an agent with a write key says which entity of Toadie a table is, and a person sees the owner that follows before approving it

1. The stand-in Toadie has a new team and an entity of that team, both read by Hypatia, and an owner is tied to the team (through the
   API). The agent calls `add_toadie_references` with "the same as" that entity and a note.
   - *Expected*: mode "suggested", one suggestion.
2. The agent says the same of an entity Toadie does not have, and then of the team itself.
   - *Expected*: `BAD_REQUEST`, both times.
3. The administrator opens the table's page.
   - *Expected*: one suggestion waits; the **Toadie** card does not show the entity and **Metadata** not the team.
4. They open the suggestions of that database.
   - *Expected*: the row "Add a Toadie reference" shows the entity's title, the agent's note, and that Toadie would give the table the
     team's owner.
5. They select the row and approve it.
   - *Expected*: before it, the page says that 1 of them can change who owns an asset; after it, "1 suggestion approved."
6. They open the table's page again.
   - *Expected*: the entity and the note on the **Toadie** card, not "via an agent"; the owner "From Toadie: team <title>"; the history
     names the key that suggested it.
7. The agent reads the table with `get_asset`.
   - *Expected*: the reference with the entity's title, state `CURRENT` and the note, without a word of the team.

## Scenario: an agent with a trusted key adds a reference at once, the page says it came through an agent, and the agent removes it again

1. With a team, its entity and a tied owner as above, the agent calls `add_toadie_references` twice with the same item.
   - *Expected*: mode "applied"; the second time it is unchanged.
2. The administrator opens the table's page.
   - *Expected*: the entity, "<key> via an agent", the owner "From Toadie: team <title>", and no suggestion.
3. The agent reads the id of the reference with `get_asset` and calls `remove_toadie_reference`.
   - *Expected*: mode "applied", removed.
4. The administrator loads the page again.
   - *Expected*: the history has two lines "via an agent"; the entity and the owner are gone.

## Not covered here (and why)

- Who may call the tools, keys limited to some databases, teams and people of Toadie, waiting for a reading that is being published:
  the server tests (`McpToadieWriteTest`, `McpToadieReadTest`, `McpReachTest`, `DatabaseBusyTest`).
- A removal that waits, a suggestion that changed since or is disputed, several about one asset, and every text in Polish: the web tests
  (`SuggestionChange.test.tsx`, `SuggestionBulkBar.test.tsx`, `SuggestionApproveModal.test.tsx`) and the server tests
  (`SuggestionReferenceTest`, `SuggestionReferenceApprovalTest`).
