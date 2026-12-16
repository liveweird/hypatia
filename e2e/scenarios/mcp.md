# Agents over MCP

- **Spec**: [tests/mcp.spec.ts](../tests/mcp.spec.ts)
- **Actors**: the seed administrator, a write-scope and a read-scope integration key
- **Owns** (exclusive server-side state): one throwaway database (`e2e-agent-…`) with a source schema of its own, the
  two keys (revoked in `finally`) and the schema-document database the agent creates (deleted in `finally`).

## Scenario: an agent with a write key describes and classifies a column and the page shows it as the agent's work, while a read key cannot

1. The agent searches for a column over `POST /integration/mcp` with the write key.
   - *Expected*: the answer is not an error and finds the column.
2. It annotates the column (description, "gdpr-personal", an origin and its note) and adds a lineage link between two
   columns.
   - *Expected*: neither call is an error.
3. A read key reads the column and then tries the same write.
   - *Expected*: it sees the description; the write is a tool error with the code `FORBIDDEN`, and the column is
     unchanged.
4. The administrator opens the column's page.
   - *Expected*: description, badge and origin with its note are shown; the History says "<key name> via an agent".
5. The administrator opens the derived column.
   - *Expected*: the link is marked "Entered by an agent" with its note and the History names the agent.
6. The agent imports a schema document for a new Redis database.
   - *Expected*: the database's import history and the run both say the agent started it ("Started by the agent …").
7. The write key is revoked.
   - *Expected*: the endpoint answers `401`.
