# Redis: an administrator catalogues the way keys are named

- **Spec**: [tests/redis.spec.ts](../tests/redis.spec.ts)
- **Actors**: the seed administrator.
- **Owns** (exclusive server-side state): throwaway databases (`e2e-redis-src-…`, `e2e-redis-open-…`), logical database 3 of the stack's own
  Redis and logical database 4 of its Redis without a password (`compose.redis.yaml`, started by global setup), which the journeys fill with
  made-up keys and flush at the end.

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
     **Sampled**; the three patterns are still in **Tables**, none of them gone from the database. The edit did not touch the
     password field, and the database still has its password (`hasPassword` is true in the API): an edit never takes one away unasked.

## Scenario: an administrator adds a Redis that has no password, by saying so, and the form never lets one be left out by accident

1. The administrator opens **New database**, names it, chooses **Redis**, gives the host of the Redis that has no password
   (`redis-open`) and the logical database `db4`.
   - *Expected*: with the password field empty **Create** stays disabled: an empty field is a forgotten password, not a Redis without one.
2. They choose TLS **Off** and switch on **This Redis has no password**.
   - *Expected*: the password field and the switch **Send the password to a server that was not verified** are gone (nothing secret is
     sent, so there is nothing to allow); the form says that without a checked certificate it cannot tell this is the server meant.
3. They create the database.
   - *Expected*: the request says `noPassword` with no password and without the word; the database is created.
4. They test the connection, then import.
   - *Expected*: the test says it can import `db4`; the import succeeds; no page holds a key name or a value of the seed.
5. They edit the database.
   - *Expected*: the switch starts on and there is no password field; switched off, the form says the connection was saved without a
     password and **Save** stays disabled until one is typed; switched on again it saves (`204`).
6. They edit it again, point it at the host of the Redis that has a password, and test the connection.
   - *Expected*: the test says the server asks for a password and the connection has none (nothing secret was sent).

## Not covered here (and why)

- A Redis behind TLS with a checked certificate, a wrong password, an ACL user with too few rights: the server tests play each of them
  against a real Redis and a scripted one (`RedisConnectorTest`, `RedisHostileServerTest`); this journey takes the administrator's word, as
  an installation with a private network would.
- A Redis without a password that is given one (`PASSWORD_NOT_SET`), an ACL user that has none, the versions 6.2 and 7, and the API's rules
  for removing a stored password: `RedisWithoutPasswordTest` and `DatabaseFormModal.redis.test.tsx`.
