import type { Asset, AssetEvent, AssetRef, Link } from "../api/assets";
import type { Owner } from "../api/owners";
import type {
  ToadieEntityState,
  ToadieMatch,
  ToadieMatchPage,
  ToadieConnection,
  ToadieReading,
  ToadieReference,
  ToadieSettings,
} from "../api/toadie";

export function asset(overrides: Partial<Asset> = {}): Asset {
  return {
    id: 10,
    kind: "TABLE",
    name: "invoices",
    path: "billing.public.invoices",
    state: "ACTIVE",
    databaseId: 1,
    databaseName: "billing",
    engine: "POSTGRESQL",
    schemaId: 5,
    schemaName: "public",
    tableId: null,
    tableName: null,
    parentId: 5,
    position: 0,
    childCount: 3,
    comment: null,
    tableType: "TABLE",
    rowEstimate: 12000,
    dataType: null,
    typeName: null,
    byteLength: null,
    charLength: null,
    numericPrecision: null,
    numericScale: null,
    nullable: null,
    defaultExpression: null,
    generated: false,
    inPrimaryKey: false,
    inUnique: false,
    inForeignKey: false,
    inIndex: false,
    allowedValues: null,
    description: null,
    origin: null,
    originNote: null,
    annotatedAt: null,
    annotatedByName: null,
    revision: 4,
    classifications: [],
    inheritedClassifications: [],
    columnClassifications: [],
    owner: null,
    toadieOwner: null,
    inheritedOwner: null,
    ownerQuestion: null,
    ...overrides,
  };
}

export function ownerRef(overrides: Partial<NonNullable<Asset["owner"]>> = {}): NonNullable<Asset["owner"]> {
  return { id: 3, key: "payments", name: "Payments squad", contact: "#payments", ...overrides };
}

/** An entry of the list of owners, as the pickers and filters read it. */
export function ownerEntry(overrides: Partial<Owner> = {}): Owner {
  return { id: 3, key: "payments", name: "Payments squad", contact: "#payments", description: null, assetCount: 1, toadieTeam: null, ...overrides };
}

/** The nearest owner above an asset: by default the one on its schema `billing`. */
export function inheritedOwner(
  overrides: Partial<NonNullable<Asset["inheritedOwner"]>> = {},
  owner: Partial<NonNullable<Asset["owner"]>> = {},
): NonNullable<Asset["inheritedOwner"]> {
  return { owner: ownerRef(owner), from: { id: 5, kind: "SCHEMA", name: "billing" }, source: "HAND", ...overrides };
}

export function column(overrides: Partial<Asset> = {}): Asset {
  return asset({
    id: 20,
    kind: "COLUMN",
    name: "email",
    path: "billing.public.invoices.email",
    tableId: 10,
    tableName: "invoices",
    parentId: 10,
    childCount: 0,
    tableType: null,
    rowEstimate: null,
    dataType: "varchar(200)",
    typeName: "varchar",
    byteLength: 800,
    nullable: true,
    ...overrides,
  });
}

export function ref(overrides: Partial<AssetRef> = {}): AssetRef {
  return {
    id: 30,
    kind: "COLUMN",
    name: "email",
    path: "billing.public.customers.email",
    state: "ACTIVE",
    databaseId: 1,
    schemaId: 5,
    tableId: 11,
    ...overrides,
  };
}

export function link(overrides: Partial<Link> = {}): Link {
  return {
    id: 90,
    kind: "REFERENCES",
    source: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }),
    target: ref({ id: 11, kind: "TABLE", name: "customers", path: "billing.public.customers", tableId: null }),
    provenance: "USER",
    constraintName: null,
    transformation: null,
    note: null,
    createdAt: 1_700_000_000_000,
    createdByName: "Alice Admin",
    ...overrides,
  };
}

/** The state of reading Toadie, as a server that does not read it answers unless told otherwise. */
function toadieReading(overrides: Partial<ToadieReading> = {}): ToadieReading {
  return {
    enabled: false,
    running: false,
    lastSuccessAt: null,
    lastAttemptAt: null,
    problem: null,
    heldBack: null,
    entityCount: 0,
    connectionRevision: 4,
    ...overrides,
  };
}

export function toadieSettings(browserUrl: string | null, reading: Partial<ToadieReading> = {}): ToadieSettings {
  return { browserUrl, reading: toadieReading(reading) };
}

/** The connection as an administrator is told it: saved once, reading, its key stored. */
export function toadieConnection(overrides: Partial<ToadieConnection> = {}): ToadieConnection {
  return {
    baseUrl: "https://toadie.internal",
    browserUrl: "https://toadie.example.test",
    hasApiKey: true,
    apiKeyUnreadable: false,
    enabled: true,
    refreshSeconds: 300,
    minRefreshSeconds: 60,
    httpAllowed: false,
    revision: 4,
    updatedAt: 1_700_000_000_000,
    updatedByName: "Alice Admin",
    usageRelations: ["uses", "produces_datasets", "consumes_datasets"],
    ...overrides,
  };
}

/** A reference said on the table `invoices`, as the table's own page reads it. */
export function toadieReference(overrides: Partial<ToadieReference> = {}): ToadieReference {
  return {
    id: 70,
    kind: "SAME",
    blueprint: "dataset",
    identifier: "invoices",
    note: null,
    createdAt: 1_700_000_000_000,
    createdByName: "Alice Admin",
    byAgent: false,
    asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }),
    inherited: false,
    title: null,
    toadieState: "NOT_READ",
    goneSince: null,
    usedBy: [],
    usedByTotal: null,
    teams: [],
    ...overrides,
  };
}

/** What is linked to `resource / orders-db`, on one page, with that entity as a server that reads no Toadie knows it. */
export function toadieMatchPage(items: ToadieMatch[], entity: Partial<ToadieEntityState> = {}): ToadieMatchPage {
  return {
    ...page(items),
    entity: { blueprint: "resource", identifier: "orders-db", title: null, toadieState: "NOT_READ", goneSince: null, ...entity },
  };
}

/** One reference to an entity of Toadie as the page that Toadie opens reads it: the asset it is said on, as the asset list shows it. */
export function toadieMatch(overrides: Partial<ToadieMatch> = {}): ToadieMatch {
  return {
    id: 70,
    kind: "SAME",
    note: null,
    createdAt: 1_700_000_000_000,
    createdByName: "Alice Admin",
    asset: asset(),
    ...overrides,
  };
}

export function event(overrides: Partial<AssetEvent> = {}): AssetEvent {
  return {
    id: 1,
    timestamp: 1_700_000_000_000,
    userId: 1,
    userName: "Alice Admin",
    userDeleted: false,
    byAgent: false,
    type: "REMOVED",
    params: {},
    ...overrides,
  };
}

export function page<T>(items: T[], total = items.length) {
  return { items, page: 1, pageSize: 20, total };
}
