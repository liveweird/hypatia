# Redis: an administrator catalogues the way keys are named

- **Spec**: [tests/redis.spec.ts](../tests/redis.spec.ts)
- **Actors**: the seed administrator.
- **Owns** (exclusive server-side state): one throwaway database (`e2e-redis-src-…`) and logical database 3 of the stack's own Redis
  (`compose.redis.yaml`, started by global setup), which the journey fills with made-up keys and flushes at the end.

## Scenario: an administrator adds a Redis, imports its key patterns and field names, narrows the scan, and no key name reaches a page

1. The administrator opens **New database**, names it and chooses the engine **Redis**.
   - *Expected*: the port is 6379, the account is called **ACL user** and starts as `default`, there is no **Database name**, the
     schemas are **Logical databases to import**, and the form says that no value is ever read and a key name is kept only as a pattern.
2. They fill in host, password, the logical database `db3` and 30 seconds as the most one import may take, and choose TLS **Off**.
   - *Expected*: the form says Redis is not connected to without a checked certificate or the switch **Send the password to a server that
     was not verified**, and **Create** stays disabled until that switch is on.
3. They create the database.
   - *Expected*: the request names database `0`, the user `default`, the logical database, 30 seconds and the switch; the page lists the
     ACL user, `db3`, "30 s" and the default of 100,000 keys marked as the default, and no database name.
4. They test the connection, then import.
   - *Expected*: the test says it can import `db3`; the import succeeds and adds the logical database `db3` as a schema with its key patterns and fields; it does not
     say the scan stopped; no page holds the name of a single key (an address, a secret project), a key as Redis names it or a value of the seed.
5. They open **Tables** for the database.
   - *Expected*: the three patterns are key patterns with what their keys are and whether they expire (`string (ttl: yes)`,
     `hash (ttl: no)`); no key name is on the page.
6. They open the pattern `user:{id}:profile`.
   - *Expected*: its **Data type** is `hash (ttl: no)`, the field names of the hash (`display_name`, `plan`, `locale`, `email`) are its
     columns, and no value or key name is on the page; the API's lists of the database's databases, schemas, tables and columns, and its import history, hold none either.
7. They edit the database, lower the most keys per import to 10 and import again.
   - *Expected*: the import says the scan stopped early and that what it did not reach was kept, and the history marks the run
     **Sampled**; the three patterns are still in **Tables**, none of them gone from the database.

## Not covered here (and why)

- A Redis behind TLS with a checked certificate, a wrong password, an ACL user with too few rights: the server tests play each of them
  against a real Redis and a scripted one (`RedisConnectorTest`, `RedisHostileServerTest`); this journey takes the administrator's word, as
  an installation with a private network would.
