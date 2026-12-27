// Catalogued databases and the imports of their schemas.

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type DatabaseEngine = Schemas["DatabaseEngine"];
export type Database = Schemas["DatabaseResponse"];
export type DatabasePage = Schemas["DatabasePage"];
export type DatabaseRequest = Schemas["DatabaseRequest"];
export type ConnectionTest = Schemas["ConnectionTestResponse"];
export type ConnectionProblem = Schemas["ConnectionProblem"];
export type TlsMode = Schemas["TlsMode"];
export type TrustedCertificate = Schemas["TrustedCertificate"];
export type SyncRun = Schemas["SyncRunResponse"];
export type SyncRunDetail = Schemas["SyncRunDetail"];
export type SyncRunPage = Schemas["SyncRunPage"];
export type SyncChange = Schemas["SyncChange"];
export type SchemaDocumentRequest = Schemas["SchemaDocumentRequest"];

/** The engines Hypatia can read over a connection; the others arrive as a schema document. */
export const CONNECTABLE_ENGINES: ReadonlyArray<DatabaseEngine> = ["POSTGRESQL", "CLICKHOUSE", "REDIS", "MYSQL", "MARIADB"];

export const DATABASE_ENGINES: ReadonlyArray<DatabaseEngine> = [
  "POSTGRESQL",
  "CLICKHOUSE",
  "REDIS",
  "MYSQL",
  "MARIADB",
  "SQL_SERVER",
  "ORACLE",
  "MONGODB",
  "CASSANDRA",
  "ELASTICSEARCH",
  "SNOWFLAKE",
  "BIGQUERY",
  "OTHER",
];

export function listDatabases(params: {
  page: number;
  pageSize: number;
  sort?: string;
  q?: string;
  engine?: DatabaseEngine;
}): Promise<DatabasePage> {
  return jsonRequest(`/api/v1/databases?${buildQuery(params)}`);
}

export const ALL_DATABASES_KEY = ["databases", "all"] as const;
const ALL_DATABASES_PAGE = 100;

/**
 * Every database, by name: for a picker that has to name each chosen one, however many there are. Reads all the pages; a database
 * that moved between two of them meanwhile is listed once.
 */
export async function listAllDatabases(): Promise<Database[]> {
  const all = new Map<number, Database>();
  for (let page = 1; ; page += 1) {
    const result = await listDatabases({ page, pageSize: ALL_DATABASES_PAGE, sort: "name" });
    for (const database of result.items) all.set(database.id, database);
    if (result.items.length === 0 || page * ALL_DATABASES_PAGE >= result.total) return [...all.values()];
  }
}

export function getDatabase(id: number): Promise<Database> {
  return jsonRequest(`/api/v1/databases/${id}`);
}

export function createDatabase(body: DatabaseRequest): Promise<Database> {
  return jsonRequest("/api/v1/databases", { method: "POST", body: JSON.stringify(body) });
}

export function updateDatabase(id: number, body: DatabaseRequest): Promise<void> {
  return voidRequest(`/api/v1/databases/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export function deleteDatabase(id: number): Promise<void> {
  return voidRequest(`/api/v1/databases/${id}`, { method: "DELETE" });
}

export function testConnection(id: number): Promise<ConnectionTest> {
  return jsonRequest(`/api/v1/databases/${id}/connection-test`, { method: "POST" });
}

export function listSyncRuns(id: number, page: number, pageSize: number): Promise<SyncRunPage> {
  return jsonRequest(`/api/v1/databases/${id}/sync-runs?${buildQuery({ page, pageSize, sort: "-id" })}`);
}

export function getSyncRun(id: number, runId: number): Promise<SyncRunDetail> {
  return jsonRequest(`/api/v1/databases/${id}/sync-runs/${runId}`);
}

/** Starts an import over the stored connection; it runs in the background, so poll `getSyncRun`. */
export function startSync(id: number, preview: boolean): Promise<SyncRun> {
  return jsonRequest(`/api/v1/databases/${id}/sync-runs`, { method: "POST", body: JSON.stringify({ preview }) });
}

/** Imports a schema described as JSON; answers when it is finished. */
export function importSchemaDocument(id: number, body: SchemaDocumentRequest): Promise<SyncRunDetail> {
  return jsonRequest(`/api/v1/databases/${id}/schema-document`, { method: "POST", body: JSON.stringify(body) });
}
