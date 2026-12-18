import type { ClassificationRef } from "../api/assets";
import type { Classification } from "../api/classifications";
import type { Database, SyncRun, SyncRunDetail, TrustedCertificate } from "../api/databases";
import type { Overview } from "../api/graph";

const COUNTS = { schemas: 0, tables: 0, columns: 0 };

export function syncRun(overrides: Partial<SyncRun> = {}): SyncRun {
  return {
    id: 7,
    databaseId: 1,
    source: "CONNECTION",
    preview: false,
    scheduled: false,
    status: "SUCCEEDED",
    startedAt: Date.now() - 3 * 60 * 60 * 1000,
    finishedAt: Date.now() - 3 * 60 * 60 * 1000 + 4000,
    startedByName: "Alice Admin",
    startedByAgent: false,
    problem: null,
    problemDetail: null,
    summary: {
      added: { schemas: 1, tables: 2, columns: 9 },
      removed: COUNTS,
      restored: COUNTS,
      renamed: COUNTS,
      changed: { schemas: 0, tables: 1, columns: 0 },
      linksAdded: 3,
      linksRemoved: 0,
      sampled: false,
    },
    ...overrides,
  };
}

export function syncRunDetail(overrides: Partial<SyncRun> = {}, changes: SyncRunDetail["changes"] = [], changesTotal = changes.length): SyncRunDetail {
  return { run: syncRun(overrides), changes, changesTotal };
}

/** The text a server stores for one certificate: the body is any base64, since the form never parses one. */
export function pem(body: string, label = "CERTIFICATE"): string {
  return `-----BEGIN ${label}-----\n${body}\n-----END ${label}-----\n`;
}

const DAY = 24 * 60 * 60 * 1000;

/** A certificate as the server lists it for an administrator: valid from a year ago to a year ahead, unless said otherwise. */
export function trustedCertificate(body: string, overrides: Partial<TrustedCertificate> = {}): TrustedCertificate {
  return {
    pem: pem(body),
    subject: `CN=${body}.db.internal`,
    issuer: "CN=Internal Root CA",
    notBefore: Date.now() - 365 * DAY,
    notAfter: Date.now() + 365 * DAY,
    sha256: "ab".repeat(32),
    authority: false,
    selfSigned: false,
    names: ["db.internal"],
    ...overrides,
  };
}

export function database(overrides: Partial<Database> = {}): Database {
  return {
    id: 1,
    assetId: 100,
    name: "billing",
    engine: "POSTGRESQL",
    createdAt: 1_700_000_000_000,
    counts: { schemas: 2, tables: 14, columns: 120 },
    hasConnection: true,
    connection: {
      host: "db.internal",
      port: 5432,
      databaseName: "billing",
      username: "hypatia_ro",
      hasPassword: true,
      tls: "VERIFIED",
      schemas: [],
      schedule: null,
      passwordToUnverifiedServer: false,
      trustedCertificates: [],
      passwordUnreadable: false,
      trustedCertificatesUnreadable: false,
      scanMaxKeys: null,
      scanMaxSeconds: null,
    },
    lastSync: syncRun(),
    ...overrides,
  };
}

export function classification(overrides: Partial<Classification> = {}): Classification {
  return {
    id: 1,
    key: "gdpr",
    name: "GDPR",
    category: "REGULATION",
    description: "Personal data of people in the EU",
    color: "violet",
    position: 0,
    assetCount: 4,
    ...overrides,
  };
}

export function classificationRef(overrides: Partial<ClassificationRef> = {}): ClassificationRef {
  return { id: 1, key: "gdpr", name: "GDPR", category: "REGULATION", color: "violet", ...overrides };
}

export function overview(overrides: Partial<Overview> = {}): Overview {
  return {
    databases: 2,
    counts: { schemas: 3, tables: 20, columns: 200 },
    describedTables: 5,
    describedColumns: 50,
    ownedTables: 8,
    classifiedColumns: 100,
    columnsWithOrigin: 20,
    references: 12,
    lineage: 4,
    duplicates: 6,
    removed: 0,
    classifications: [{ classification: classificationRef(), tables: 2, columns: 9 }],
    recentSyncs: [{ databaseName: "billing", run: syncRun() }],
    ...overrides,
  };
}
