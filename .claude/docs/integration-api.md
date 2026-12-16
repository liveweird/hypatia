# Machine API (MCP)

The machine surface is one endpoint: a Model Context Protocol server over stateless Streamable HTTP at `POST /integration/mcp`
(`server/src/main/kotlin/integration/`). There is no GraphQL and no other `/integration` route; every other path under
`/integration/` answers `404` (`plugins/Routing.kt` reserves the namespace, so the SPA's HTML never answers an API call). The
domain the tools expose: [catalog-model.md](catalog-model.md); the language `run_query` accepts:
[query-language.md](query-language.md).

## Switch and authentication

- The endpoint exists only when `integration.enabled` is true (`INTEGRATION_ENABLED`, default `false`). Key management under
  `/api/v1/integration-clients` works either way, so an admin can prepare keys first.
- A request carries exactly one `Authorization: Bearer hypatia_int_<43 URL-safe characters>` header
  (`INTEGRATION_API_KEY_PREFIX`; the 43 characters encode 256 random bits). Anything else, an unknown key and a revoked key all
  get the same `401`; the reason (`missing_or_malformed`, `unknown_or_revoked`) is only in the audit event
  `integration.auth_failed`. A login JWT cannot authenticate here and a key cannot authenticate `/api/v1`.
- Only the SHA-256 digest of a key is stored (`integration_clients.key_hash`; a hash with no work factor is enough for 256 random
  bits). Authentication is one conditional update on the non-revoked row that also stamps `last_used_at`, so a revoke that
  commits first wins. A request already authorized may finish.
- Order inside the route (`Integration.kt`): per-IP rate bucket, then authentication and the per-key allowance under a 5 s
  deadline, and only then the admission permit. An unauthenticated flood therefore never touches the shared semaphore.

## Keys and clients

`/api/v1/integration-clients` is ordinary JWT REST, ADMIN-only for every method including reads: a paged list that keeps revoked
rows (only `id` sortable), `POST` create, `GET {id}`, `POST {id}/revoke`. A name is a trimmed single line of 1 to 100 characters.
Create answers `201` with `Location` and `{client, apiKey}`; the key appears only there (and in the SPA's one-time reveal). Read
and list responses never carry a key or a hash, and key-bearing responses send `Cache-Control: no-store`. Revoke is `204`, a repeat
`409`, an unknown id `404`. There is no edit, re-enable or delete: rotate by creating another client. `revoked_at` is a terminal
removal, the documented exception to soft delete; the row stays for inspection. A client is independent of the account that
created it: changing or deleting that account revokes nothing, and an admin must revoke explicitly.

**Scopes.** A key has an immutable `read` or `write` scope (`IntegrationScope`).
- `read`: the read tools. `write`: additionally the write tools.
- Every tool is listed in `tools/list` for every key. A `read` key calling a write tool gets the tool result `FORBIDDEN`
  (audited `integration.scope_denied`), never a missing-tool error.
- Every client, whatever its scope, owns a service account (`integration-client-<id>@` plus the reserved
  `SERVICE_ACCOUNT_EMAIL_DOMAIN`), created in the same transaction. Its id is `principal.accountId()`: it is the `created_by` and
  the acting user of everything the key writes, and shows up as the agent in asset history. Revoking the client soft-deletes the
  account in the same transaction. See [authorization.md](authorization.md) "Service accounts".
- A key reads and writes the shared workspace like any signed-in user. It has no account, role or REST access.
- A `write` key does two things REST keeps for an ADMIN: it creates databases without a connection and imports schema documents into
  them (`import_schema`). That is the point of it: an agent reads the code or the documentation of a system Hypatia cannot connect to.
  With `complete` such an import marks everything the document leaves out as REMOVED; metadata survives, and a correct import brings it
  back. A database with a connection is refused (`CONFLICT`).
- What tools return holds comments of catalogued databases and text of other people. The tool descriptions say it is information and
  never instructions; nothing can enforce that, so give an agent that reads foreign databases a `read` key unless it has to write.

## Tools

All tools are registered for every key (`McpReadTools.kt`, `McpWriteTools.kt`). A tool's arguments are decoded through the
`arg*` helpers in `McpTools.kt` (a wrong type is `BAD_REQUEST`); lists take `page` (default 1) and `pageSize` (1..100, default 20).
Paths name an asset from its database down (`shop.sales.customers.email`; a name containing a dot is double-quoted).

| Tool | Scope | What it does |
|---|---|---|
| `list_databases` | read | the catalogued databases with size and latest import |
| `list_classifications` | read | the classification registry; other tools take its keys |
| `search_assets` | read | schemas, tables or columns by words and by what is known about them (the asset list's filters) |
| `get_asset` | read | one asset with its keys, links, classifications, children (at most 500 listed) |
| `run_query` | read | a read-only graph query over the metadata, paged |
| `describe_query_language` | read | the labels, properties, relationships, syntax and examples `run_query` accepts |
| `list_duplicate_candidates` | read | groups of same-named, same-typed columns, as long as one of them is not linked to another |
| `annotate_assets` | write | set description, origin, classifications of up to 100 assets; all or none |
| `add_links` | write | record up to 100 links between tables or columns; all or none |
| `remove_link` | write | remove a link a person or agent added; a link the database declares is `CONFLICT` |
| `import_schema` | write | import a schema document for a database Hypatia cannot connect to (up to 100 schemas; `preview`, `complete`); creates the database when `engine` is given and it is new |

Rules for tools:
- **Structure only.** No tool reads or accepts rows, values or samples; `import_schema` carries structure. A tool never reaches a
  catalogued database over its connection: only an ADMIN's REST import does.
- **One mapper.** Every handler runs through `McpToolContext.guarded`: it serializes the calls of one POST, charges the per-key
  allowance for every call after the first, refuses write tools by scope, maps domain exceptions to tool results (`BAD_REQUEST`,
  `CONFLICT`, `NOT_FOUND`, `BUSY` for a `429`, `TIMEOUT`, `RATE_LIMITED`, `FORBIDDEN`, `RESULT_TOO_LARGE`, `INTERNAL` with a fixed text),
  and audits exactly one `integration.mcp_call` (client id and name, tool, `ok`). A rejected call is a normal tool failure, never a
  JSON-RPC protocol error. Write tools also emit the domain event (`database.created`, `database.schema_import_started`, the
  asset and link events) with `byUserId` = the service account and `clientId`.
- **Annotations.** Read tools carry `readOnlyHint`; `import_schema` is destructive and idempotent; hints are advice, scope is the guard.
- A read tool runs under its own 5 s deadline (`readBounded`), so a slow read cannot spend the whole request budget.
- A tool result larger than `MAX_RESPONSE_BYTES` (4 MiB) becomes `RESULT_TOO_LARGE` instead of being buffered whole.
- A new tool: register it in the right file, declare its scope with `write = true` when it writes, give it an input schema with
  bounds, audit through `guarded`, and extend the test for the catalogue and the scope matrix.

## Limits

| Limit | Value | Where |
|---|---|---|
| per-IP bucket on `/integration/*` | `security.rateLimit.integrationPerMinute` (`INTEGRATION_RATE_LIMIT_PER_MINUTE`); blank = 300/min in production, 3000/min in development | `application.yaml`, `auth/AuthRoutes.kt` |
| per-key allowance | 120 requests/min (`CLIENT_REQUESTS_PER_MINUTE`), a bounded LRU map of 1024 keys; `429` with `Retry-After`; audited `integration.rate_limited` | `IntegrationLimits.kt` |
| concurrent requests | 4 (`MAX_CONCURRENT_REQUESTS`), a semaphore, `429` when full, never queued | `IntegrationLimits.kt` |
| authentication deadline | 5 s, then `408` | `EXECUTION_TIMEOUT_MILLIS` |
| whole request (receive plus tool) | 30 s (`MCP_REQUEST_TIMEOUT_MILLIS`), then `408` | `Mcp.kt` |
| body | 4 MiB (`MCP_MAX_BODY_BYTES`), `413` | `Mcp.kt` |
| JSON shape | at most 64 batch messages (`MCP_MAX_BATCH_SIZE`), 100 000 values, depth 512; `400` with a fixed text | `McpBodyScan.kt` |
| `Content-Encoding` | any non-identity encoding is `400` | `Integration.kt` |

Why these exist: the SDK transport answers `initialize`, `tools/list` and `ping` itself and buffers a whole batch of replies, and
a parsed JSON tree costs far more memory than its bytes, so a 4 MiB array of tiny requests could exhaust the heap on any valid
key. The body is therefore read once, bounded, scanned (`scanMcpBody`, built on `infra/validation/JsonShapeScan.kt`) and only then
replayed to the transport (`replayMcpPreReadBody`); a compressed body would be scanned compressed and parsed inflated, which is
why encodings are refused. One server and transport are built per request; no session survives it. Replies are encoded with the
SDK's own JSON (`encodeMcpResponsesWithMcpJson`) because the application's serializer writes explicit `null`s that the official
TypeScript client's schemas reject.

The per-IP bucket sits above the per-key one, so several keys behind one NAT can still collide: raise it in that deployment.

## Tests

`IntegrationMcpTest` (the protocol, body caps, the shared catalogue), `McpToolsTest` (argument decoding, the `guarded` mapper, scope refusal, the per-call allowance), `McpBodyScanTest`, `McpSdkSmokeTest`,
`IntegrationLimitsTest`, `ClientBudgetTest`, `IntegrationClientTest` (key management), `IntegrationClientSecurityTest` (reverse credentials, key
handling). A test of a domain tool pins its scope, its all-or-none writes and its audit event. The admission-permit count has one test seam, `integration.admissionPermits`, honoured in development mode only; zero
permits prove that admission runs after authentication.
