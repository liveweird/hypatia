// A stand-in Toadie for the e2e journeys that read Toadie (e2e/compose.toadie.yaml). It is NOT a real Toadie: it answers the three
// queries Hypatia sends (server/src/main/kotlin/toadie/ToadieExchange.kt) over a small fictional ontology held in memory, the way
// Toadie answers them: entities and blueprints in id order, pages of 1 to 100, a `revision` as decimal text that every change raises,
// `401` without the key, `429` with `Retry-After`. Node built-ins only, no npm dependencies.
//
// What Hypatia must never do is refused (`400`), logged and remembered in `violations`: selecting `properties`, naming `_user`, asking
// for entities without a blueprint, and sending any other text than one of the three queries (this stub returns a fixed shape, so a
// changed query has to be changed here too).
//
// Endpoints:
//   POST   /integration/graphql          what Hypatia calls, with `Authorization: Bearer <key>`
//   GET    /healthz
//   The CONTROL endpoints are for journeys only. A real Toadie has nothing like them, and Hypatia never calls them. No key.
//   GET    /control/state                revision, entities, what is set to fail, violations, requests answered by operation
//   POST   /control/entities             add {blueprint, identifier, title, team?, relations?}; 201 {id, revision}
//   PATCH  /control/entities/{id}        change any of {identifier, title, team, relations}; a new identifier is followed by what names it
//   DELETE /control/entities/{id}        409 while another entity names it, as in Toadie
//   DELETE /control/entities?prefix=e2e-… removes every added entity whose identifier starts so (the cleanup of a journey)
//   POST   /control/fail                 {requests, status, retryAfterSeconds?}: the next requests of Hypatia get that; requests 0 ends it
//   POST   /control/down                 {down}: while true, a request of Hypatia has its connection closed unanswered
//   POST   /control/revision             {lowerBy}: the revision goes back, as after a restore from a backup; Hypatia then holds its
//                                        reading back until an administrator accepts it
//   POST   /control/reset                back to the seed, nothing failing, not down, no violations
//
// Isolation: the seeded entities cannot be changed or removed, and every added identifier starts with `e2e-`, so a journey owns what
// it adds under a prefix of its own. Failing, being down, a lowered revision and reset act on everybody (e2e/README.md, "The stand-in
// Toadie").
//
// Env:
//   STUB_TOADIE_PORT      listen port                                                 (default 18091)
//   STUB_TOADIE_API_KEY   the one key; the suite connects the app with it (tests/toadieStub.ts) (default e2e-only-not-a-secret)
//
// Logging: one line per request, method, path and the operation's name; never a header, so never the key.
import { createServer } from "node:http";
import { timingSafeEqual } from "node:crypto";
import { URL } from "node:url";

const PORT = Number(process.env.STUB_TOADIE_PORT ?? 18091);
const API_KEY = process.env.STUB_TOADIE_API_KEY ?? "e2e-only-not-a-secret";
const OWN_PREFIX = "e2e-";
const MAX_BODY_BYTES = 256 * 1024;
const MAX_PAGE_SIZE = 100;
const DEFAULT_PAGE_SIZE = 20;
const MAX_VIOLATIONS = 50;

// The texts of ToadieExchange.kt, compared with runs of white space taken as one space.
const QUERIES = {
  HypatiaToadieRevision: {
    field: "blueprints",
    text: "query HypatiaToadieRevision { blueprints(page: 1, pageSize: 1) { revision } }",
  },
  HypatiaToadieBlueprints: {
    field: "blueprints",
    text:
      "query HypatiaToadieBlueprints($page: Int!, $pageSize: Int!) { " +
      "blueprints(page: $page, pageSize: $pageSize) { items { identifier relations } page pageSize total revision } }",
  },
  HypatiaToadieEntities: {
    field: "entities",
    text:
      "query HypatiaToadieEntities($blueprint: String!, $page: Int!, $pageSize: Int!) { " +
      "entities(blueprint: $blueprint, page: $page, pageSize: $pageSize) " +
      "{ items { id blueprint identifier title team relations } page pageSize total revision } }",
  },
};

// The seed, modelled on Toadie's sample model. Every name is fictional and there is no person in it.

const relation = (title, target, many = false) => ({ title, target, required: false, many });

/** In id order, which is the order they are listed in. `_user` is listed, as Toadie lists it, and has nobody. */
const BLUEPRINTS = [
  { identifier: "_team", relations: { parent: relation("Parent team", "_team") } },
  { identifier: "_user", relations: {} },
  { identifier: "resource", relations: { depends_on: relation("Depends on", "resource", true) } },
  { identifier: "dataset", relations: { stored_in: relation("Stored in", "resource") } },
  {
    identifier: "service",
    relations: {
      depends_on: relation("Depends on", "service", true),
      uses: relation("Uses", "resource", true),
      produces_datasets: relation("Produces datasets", "dataset", true),
      consumes_datasets: relation("Consumes datasets", "dataset", true),
    },
  },
];

const seeded = (blueprint, identifier, title, team, relations = {}) => ({ blueprint, identifier, title, team, relations });

const SEED = [
  seeded("_team", "platform-tribe", "Platform Tribe", null),
  seeded("_team", "payments-squad", "Payments Squad", null, { parent: "platform-tribe" }),
  seeded("_team", "retail-tribe", "Retail Tribe", null),
  seeded("resource", "orders-db", "Orders database", "retail-tribe"),
  seeded("resource", "payments-db", "Payments database", "payments-squad"),
  seeded("resource", "catalog-db", "Catalog database", "retail-tribe"),
  seeded("resource", "session-cache", "Session cache", "retail-tribe"),
  // Two teams, so that no owner follows; and one that has no team and that nothing names.
  seeded("resource", "shared-warehouse", "Shared warehouse", ["payments-squad", "retail-tribe"]),
  seeded("resource", "idle-archive", "Idle archive", null),
  seeded("dataset", "orders", "Orders", "retail-tribe", { stored_in: "orders-db" }),
  seeded("dataset", "payments-ledger", "Payments ledger", "payments-squad", { stored_in: "payments-db" }),
  seeded("dataset", "product-catalog", "Product catalog", "retail-tribe", { stored_in: "catalog-db" }),
  seeded("service", "storefront-web", "Storefront Web", "retail-tribe", {
    uses: ["session-cache"],
    consumes_datasets: ["orders"],
  }),
  seeded("service", "checkout-service", "Checkout Service", "payments-squad", {
    uses: ["orders-db", "payments-db"],
    produces_datasets: ["orders", "payments-ledger"],
  }),
  seeded("service", "catalog-service", "Catalog Service", "retail-tribe", {
    uses: ["catalog-db"],
    produces_datasets: ["product-catalog"],
  }),
  seeded("service", "ledger-reporting", "Ledger Reporting", "payments-squad", {
    consumes_datasets: ["payments-ledger", "orders"],
  }),
].map((entity, index) => ({ id: index + 1, seed: true, ...entity }));

// The state. A revision and an added id start from the clock, so that after a restart of this container the revision is higher than
// any Hypatia has stored (a lower one it refuses to publish) and no added id names a different entity than before.

let entities;
let revision = Date.now();
let nextId = Math.floor(Date.now() / 1000);
let failing;
let down;
let violations;
let requests;

function reset() {
  entities = structuredClone(SEED);
  failing = null;
  down = false;
  violations = [];
  requests = {};
}
reset();

function json(res, status, body, extra = {}, type = "application/json") {
  res.writeHead(status, { "Content-Type": `${type}; charset=utf-8`, "Cache-Control": "no-store", ...extra });
  res.end(JSON.stringify(body));
}

/** Toadie's error body (RFC 7807). */
function problem(res, status, title, detail, extra = {}) {
  json(res, status, { type: "about:blank", title, status, detail }, extra, "application/problem+json");
}

class Refusal extends Error {
  constructor(status, detail) {
    super(detail);
    this.status = status;
  }
}

const TITLES = { 400: "Bad Request", 404: "Not Found", 409: "Conflict", 413: "Payload Too Large" };

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size <= MAX_BODY_BYTES) chunks.push(chunk);
    });
    req.on("end", () => {
      if (size > MAX_BODY_BYTES) reject(new Refusal(413, "Request body is too large"));
      else resolve(Buffer.concat(chunks).toString("utf8"));
    });
    req.on("error", reject);
  });
}

async function readObject(req) {
  let body;
  try {
    body = JSON.parse(await readBody(req));
  } catch (error) {
    if (error instanceof Refusal) throw error;
    throw new Refusal(400, "Request body is missing or not valid JSON");
  }
  if (!isObject(body)) throw new Refusal(400, "Request body is missing or not valid JSON");
  return body;
}

const isObject = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
const isText = (value, max) => typeof value === "string" && value.trim() !== "" && value.length <= max;
const collapsed = (text) => text.replace(/\s+/g, " ").trim();

// What Hypatia calls.

function authorized(req) {
  const match = /^bearer[\t ]+(\S+)[\t ]*$/i.exec(req.headers.authorization ?? "");
  if (!match) return false;
  const given = Buffer.from(match[1]);
  const expected = Buffer.from(API_KEY);
  return given.length === expected.length && timingSafeEqual(given, expected);
}

/** Why this is something Hypatia must never send, or null. */
function forbidden(query, operationName, variables) {
  const blueprint = variables.blueprint;
  if (/\bproperties\b/i.test(query)) return "the query selects `properties`";
  if (/_user/i.test(query) || (typeof blueprint === "string" && blueprint.trim().toLowerCase() === "_user")) {
    return "the request names `_user`";
  }
  if ((operationName === "HypatiaToadieEntities" || /\bentities\b/.test(query)) && !isText(blueprint, Infinity)) {
    return "entities are asked for without a blueprint";
  }
  const known = Object.hasOwn(QUERIES, operationName) ? QUERIES[operationName] : undefined;
  if (!known) return "the operation is none of the three of ToadieExchange.kt";
  if (collapsed(query) !== known.text) return `the text of ${operationName} is not the one of ToadieExchange.kt`;
  return null;
}

/** GraphQL's own error answer: `200`, and no data for the field. */
function graphqlError(res, field, message) {
  json(res, 200, {
    errors: [{ message, path: [field], extensions: { classification: "DataFetchingException" } }],
    data: { [field]: null },
  });
}

function pageOf(rows, page, pageSize) {
  return {
    items: rows.slice((page - 1) * pageSize, page * pageSize),
    page,
    pageSize,
    total: rows.length,
    revision: String(revision),
  };
}

function answer(res, operationName, variables) {
  const { field } = QUERIES[operationName];
  if (operationName === "HypatiaToadieRevision") return json(res, 200, { data: { blueprints: { revision: String(revision) } } });

  const page = variables.page ?? 1;
  const pageSize = variables.pageSize ?? DEFAULT_PAGE_SIZE;
  if (!Number.isInteger(page) || page < 1) return graphqlError(res, field, "page must be >= 1");
  if (!Number.isInteger(pageSize) || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
    return graphqlError(res, field, `pageSize must be between 1 and ${MAX_PAGE_SIZE}`);
  }
  if (operationName === "HypatiaToadieBlueprints") return json(res, 200, { data: { blueprints: pageOf(BLUEPRINTS, page, pageSize) } });

  // Toadie filters by blueprint without case; a blueprint it does not have brings nothing.
  const wanted = variables.blueprint.toLowerCase();
  const rows = entities
    .filter((entity) => entity.blueprint.toLowerCase() === wanted)
    .sort((a, b) => a.id - b.id)
    .map(({ id, blueprint, identifier, title, team, relations }) => ({
      id: String(id),
      blueprint,
      identifier,
      title,
      team,
      relations,
    }));
  return json(res, 200, { data: { entities: pageOf(rows, page, pageSize) } });
}

async function handleGraphql(req, res) {
  if (down) {
    console.log("POST /integration/graphql (down)");
    return req.socket.destroy();
  }
  if (!authorized(req)) return problem(res, 401, "Unauthorized", "Missing or invalid integration API key");
  if (failing) {
    const { status, retryAfterSeconds } = failing;
    failing.requests -= 1;
    if (failing.requests === 0) failing = null;
    console.log(`POST /integration/graphql (made to fail: ${status})`);
    if (status === 429) {
      return problem(res, 429, "Too Many Requests", "Integration client rate limit exceeded — retry later", {
        "Retry-After": String(retryAfterSeconds),
      });
    }
    // A `200` that fails is how Toadie refuses a page over its own budgets.
    if (status === 200) return json(res, 200, { errors: [{ message: "Internal error" }], data: null });
    return problem(res, status, "Error", "The stub was told to fail this request");
  }
  if ((req.headers["content-type"] ?? "").split(";")[0].trim().toLowerCase() !== "application/json") {
    return problem(res, 400, "Bad Request", "Content-Type must be application/json");
  }
  const body = await readObject(req);
  if (typeof body.query !== "string") return problem(res, 400, "Bad Request", "Request body is missing or not valid JSON");
  const operationName = String(body.operationName ?? "");
  const variables = isObject(body.variables) ? body.variables : {};
  const why = forbidden(body.query, operationName, variables);
  if (why) {
    console.error(`REFUSED ${JSON.stringify(operationName.slice(0, 100))}: ${why}`);
    if (violations.length < MAX_VIOLATIONS) violations.push(why);
    return problem(res, 400, "Bad Request", `stub-toadie refused the request: ${why}`);
  }
  console.log(`POST /integration/graphql ${operationName}`);
  requests[operationName] = (requests[operationName] ?? 0) + 1;
  return answer(res, operationName, variables);
}

// The control endpoints.

function blueprintNamed(identifier) {
  const blueprint = BLUEPRINTS.find((it) => it.identifier === identifier);
  if (!blueprint || identifier === "_user") throw new Refusal(400, "blueprint must be _team, resource, dataset or service");
  return blueprint;
}

function checkIdentifier(identifier, blueprint, self) {
  if (!isText(identifier, 200) || !/^[\p{L}0-9@_.+:\\/='-]+$/u.test(identifier) || !identifier.startsWith(OWN_PREFIX)) {
    throw new Refusal(400, `identifier must start with ${OWN_PREFIX}, be at most 200 characters and hold no space`);
  }
  if (entities.some((it) => it !== self && it.blueprint === blueprint && it.identifier === identifier)) {
    throw new Refusal(409, "The blueprint has an entity with this identifier");
  }
  return identifier;
}

function checkTitle(title) {
  if (!isText(title, 200)) throw new Refusal(400, "title must be a text of 1 to 200 characters");
  return title;
}

/** Nothing, a text or a list of texts, as Toadie keeps it. A team need not exist. */
function checkTeam(team) {
  if (team === null || isText(team, 200)) return team;
  if (Array.isArray(team) && team.every((it) => isText(it, 200))) return team;
  throw new Refusal(400, "team must be null, a text or a list of texts");
}

/** The relations the blueprint declares, one target or a list as it says. A target need not exist. */
function checkRelations(relations, blueprint) {
  if (!isObject(relations)) throw new Refusal(400, "relations must be an object");
  for (const [name, value] of Object.entries(relations)) {
    if (!Object.hasOwn(blueprint.relations, name)) throw new Refusal(400, `${blueprint.identifier} has no relation ${name}`);
    const { many } = blueprint.relations[name];
    const shaped = many ? Array.isArray(value) && value.every((it) => isText(it, 200)) : isText(value, 200);
    if (value !== null && !shaped) throw new Refusal(400, `${name} must be ${many ? "a list of identifiers" : "one identifier"}`);
  }
  return relations;
}

function ownEntity(id) {
  const entity = entities.find((it) => it.id === id);
  if (!entity) throw new Refusal(404, "No such entity");
  if (entity.seed) throw new Refusal(409, "A seeded entity is shared by the journeys and cannot be changed");
  return entity;
}

const named = (value, identifier) => (Array.isArray(value) ? value.includes(identifier) : value === identifier);
const renamed = (value, from, to) => {
  if (Array.isArray(value)) return value.map((it) => (it === from ? to : it));
  return value === from ? to : value;
};
const targets = (holder, name, blueprint) => blueprintNamed(holder.blueprint).relations[name]?.target === blueprint;

/** What Toadie rewrites when an identifier changes: the relations that target the blueprint and, for a team, every `team`. */
function follow(blueprint, from, to) {
  for (const holder of entities) {
    for (const [name, value] of Object.entries(holder.relations)) {
      if (targets(holder, name, blueprint)) holder.relations[name] = renamed(value, from, to);
    }
    if (blueprint === "_team") holder.team = renamed(holder.team, from, to);
  }
}

function referrers(entity) {
  return entities
    .filter(
      (holder) =>
        holder !== entity &&
        (Object.entries(holder.relations).some(([name, value]) => targets(holder, name, entity.blueprint) && named(value, entity.identifier)) ||
          (entity.blueprint === "_team" && named(holder.team, entity.identifier))),
    )
    .map((holder) => `${holder.blueprint}/${holder.identifier}`);
}

function addEntity(body) {
  const blueprint = blueprintNamed(body.blueprint);
  const entity = {
    id: nextId,
    seed: false,
    blueprint: blueprint.identifier,
    identifier: checkIdentifier(body.identifier, blueprint.identifier),
    title: checkTitle(body.title),
    team: checkTeam(body.team ?? null),
    relations: checkRelations(body.relations ?? {}, blueprint),
  };
  nextId += 1;
  entities.push(entity);
  revision += 1;
  return { id: entity.id, revision: String(revision) };
}

/** Judges everything before changing anything. */
function changeEntity(id, body) {
  const entity = ownEntity(id);
  const next = {};
  if (body.identifier !== undefined) next.identifier = checkIdentifier(body.identifier, entity.blueprint, entity);
  if (body.title !== undefined) next.title = checkTitle(body.title);
  if (body.team !== undefined) next.team = checkTeam(body.team);
  if (body.relations !== undefined) next.relations = checkRelations(body.relations, blueprintNamed(entity.blueprint));
  const before = entity.identifier;
  Object.assign(entity, next);
  if (entity.identifier !== before) follow(entity.blueprint, before, entity.identifier);
  revision += 1;
  return { id: entity.id, revision: String(revision) };
}

function removeEntity(id) {
  const entity = ownEntity(id);
  const holders = referrers(entity);
  if (holders.length > 0) throw new Refusal(409, `The entity is named by ${holders.join(", ")}`);
  entities = entities.filter((it) => it !== entity);
  revision += 1;
  return { id, revision: String(revision) };
}

function removeByPrefix(prefix) {
  if (!prefix.startsWith(OWN_PREFIX) || prefix.length === OWN_PREFIX.length) {
    throw new Refusal(400, `prefix must start with ${OWN_PREFIX} and say more`);
  }
  const before = entities.length;
  entities = entities.filter((it) => it.seed || !it.identifier.startsWith(prefix));
  if (entities.length !== before) revision += 1;
  return { removed: before - entities.length, revision: String(revision) };
}

/** Takes the revision back, which a change of an entity never does: only a restored or another Toadie would. */
function lowerRevision({ lowerBy }) {
  if (!Number.isInteger(lowerBy) || lowerBy < 1 || lowerBy > revision) {
    throw new Refusal(400, "lowerBy must be a whole number from 1 to the revision");
  }
  revision -= lowerBy;
  return { revision: String(revision) };
}

function setFailing({ requests: count, status, retryAfterSeconds = 1 }) {
  if (!Number.isInteger(count) || count < 0) throw new Refusal(400, "requests must be a whole number, 0 or more");
  if (count === 0) {
    failing = null;
    return;
  }
  if (!Number.isInteger(status) || !(status === 200 || (status >= 400 && status <= 599))) {
    throw new Refusal(400, "status must be 200 (a GraphQL error) or 400 to 599");
  }
  if (!Number.isInteger(retryAfterSeconds) || retryAfterSeconds < 0) {
    throw new Refusal(400, "retryAfterSeconds must be a whole number, 0 or more");
  }
  failing = { requests: count, status, retryAfterSeconds };
}

async function handleControl(req, res, url) {
  const route = `${req.method} ${url.pathname}`;
  const one = /^\/control\/entities\/(\d+)$/.exec(url.pathname);
  if (route === "GET /control/state") {
    return json(res, 200, { revision: String(revision), entities, failing, down, violations, requests });
  }
  if (route === "POST /control/entities") return json(res, 201, addEntity(await readObject(req)));
  if (one && req.method === "PATCH") return json(res, 200, changeEntity(Number(one[1]), await readObject(req)));
  if (one && req.method === "DELETE") return json(res, 200, removeEntity(Number(one[1])));
  if (route === "DELETE /control/entities") return json(res, 200, removeByPrefix(url.searchParams.get("prefix") ?? ""));
  if (route === "POST /control/fail") {
    setFailing(await readObject(req));
    return json(res, 200, { failing });
  }
  if (route === "POST /control/down") {
    const body = await readObject(req);
    if (typeof body.down !== "boolean") throw new Refusal(400, "down must be true or false");
    down = body.down;
    return json(res, 200, { down });
  }
  if (route === "POST /control/revision") return json(res, 200, lowerRevision(await readObject(req)));
  if (route === "POST /control/reset") {
    reset();
    // Raised, never taken back: Hypatia does not publish a reading whose revision is lower than the one it has.
    revision += 1;
    return json(res, 200, { revision: String(revision) });
  }
  return problem(res, 404, "Not Found", "No such control endpoint");
}

const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url ?? "/", "http://stub-toadie");
    if (req.method === "GET" && url.pathname === "/healthz") return json(res, 200, { status: "ok" });
    if (req.method === "POST" && url.pathname === "/integration/graphql") return await handleGraphql(req, res);
    if (url.pathname.startsWith("/control/")) {
      console.log(`${req.method} ${url.pathname}`);
      return await handleControl(req, res, url);
    }
    return problem(res, 404, "Not Found", "No such resource");
  } catch (error) {
    if (error instanceof Refusal) return problem(res, error.status, TITLES[error.status] ?? "Error", error.message);
    console.error(error);
    return problem(res, 500, "Internal Server Error", "The stub failed");
  }
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`stub-toadie listening on ${PORT}`);
});
