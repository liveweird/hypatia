# Agents over MCP

- **Spec**: [tests/mcp.spec.ts](../tests/mcp.spec.ts)
- **Actors**: the seed administrator, a trusted-scope, a write-scope and a read-scope integration key
- **Owns** (exclusive server-side state): throwaway databases (`e2e-agent-…`, one per journey) with a source schema of their
  own, the keys (revoked in `finally`) and the schema-document database the first journey's agent creates (deleted in `finally`).

## Scenario: an agent with a trusted key describes and classifies a column and the page shows it as the agent's work, while a read key cannot

1. The agent searches for a column over `POST /integration/mcp` with the trusted key.
   - *Expected*: the answer is not an error and finds the column.
2. It annotates the column (description, "gdpr-personal", an origin and its note) and adds a lineage link between two
   columns.
   - *Expected*: neither call is an error, and both answer `mode: "applied"`.
3. A read key reads the column and then tries the same write.
   - *Expected*: it sees the description; the write is a tool error with the code `FORBIDDEN`, and the column is
     unchanged.
4. The administrator opens the column's page.
   - *Expected*: description, badge and origin with its note are shown; the History says "<key name> via an agent".
5. The administrator opens the derived column.
   - *Expected*: the link is marked "Entered by an agent" with its note and the History names the agent.
6. The agent imports a schema document for a new Redis database.
   - *Expected*: the database's import history and the run both say the agent started it ("Started by the agent …").
7. The trusted key is revoked.
   - *Expected*: the endpoint answers `401`.

## Scenario: an agent with a write key only suggests: nothing is confirmed until a person approves, and no key can approve

1. An agent with a write key annotates a column over `POST /integration/mcp`: a description and the classification
   "gdpr-personal".
   - *Expected*: the answer is not an error, has `mode: "suggested"`, and counts two suggested and two pending.
2. The agent reads the column back, and the administrator reads it through the API and opens its page.
   - *Expected*: the description the agent suggested is not a description anywhere (the agent's own read lists it apart, under
     its two waiting `suggestions`, and has no description or classification; the API has none; the Metadata card does not show it),
     the column has no classification, and the History, once it has loaded, says "Nothing recorded yet." and nothing about an agent.
3. The administrator lists the suggestions of the database through `GET /api/v1/suggestions`.
   - *Expected*: `200` and two waiting suggestions.
4. The write key calls `POST /api/v1/suggestions/approve`.
   - *Expected*: `401`: no key decides, whatever its scope.
5. The write key is revoked and the throwaway database is removed (also when an assertion fails).
