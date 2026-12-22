// Databases, schemas, tables and columns, what is known about them, and the links between them.

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";
import type { ToadieLinkFilter } from "./toadie";

type Schemas = components["schemas"];
export type Asset = Schemas["AssetResponse"];
export type AssetDetail = Schemas["AssetDetailResponse"];
export type AssetPage = Schemas["AssetPage"];
export type AssetRef = Schemas["AssetRef"];
export type AssetKind = Schemas["AssetKind"];
export type AssetState = Schemas["AssetState"];
export type TableType = Schemas["TableType"];
export type DataOrigin = Schemas["DataOrigin"];
export type KeyKind = Schemas["KeyKind"];
export type Link = Schemas["LinkResponse"];
export type LinkKind = Schemas["LinkKind"];
export type LinkTransformation = Schemas["LinkTransformation"];
export type LinkRequest = Schemas["LinkRequest"];
export type AssetEvent = Schemas["AssetEvent"];
export type AssetEventPage = Schemas["AssetEventPage"];
export type AssetMetadataRequest = Schemas["AssetMetadataRequest"];
export type AssetBulkMetadataRequest = Schemas["AssetBulkMetadataRequest"];
export type DuplicateCandidatePage = Schemas["DuplicateCandidatePage"];
export type ClassificationRef = Schemas["ClassificationRef"];

export const TABLE_TYPES: ReadonlyArray<TableType> = [
  "TABLE",
  "PARTITIONED_TABLE",
  "VIEW",
  "MATERIALIZED_VIEW",
  "FOREIGN_TABLE",
  "DICTIONARY",
  "KEY_PATTERN",
  "OTHER",
];
export const DATA_ORIGINS: ReadonlyArray<DataOrigin> = [
  "MANUAL_INPUT",
  "API_IMPORT",
  "FILE_IMPORT",
  "EVENT_STREAM",
  "CALCULATED",
  "COPIED",
  "SYSTEM_GENERATED",
  "OTHER",
];
export const LINK_KINDS: ReadonlyArray<LinkKind> = ["REFERENCES", "DERIVED_FROM", "DUPLICATES"];
export const LINK_TRANSFORMATIONS: ReadonlyArray<LinkTransformation> = ["COPY", "TRANSFORMED", "AGGREGATED"];

/** The filters the asset lists and the graph share, named as the API's parameters. */
export type AssetFilters = {
  q?: string;
  databaseId?: number;
  schemaId?: number;
  classification?: string[];
  unclassified?: boolean;
  owner?: string[];
  unowned?: boolean;
  origin?: DataOrigin;
  described?: boolean;
  tableType?: TableType;
  /** By the references to Toadie in effect (its own and those above it); the lists and the graph, not the explorer's tree. */
  toadieReference?: ToadieLinkFilter;
};

export type AssetListParams = AssetFilters & {
  /** Tables and columns only, and only the lists' own: the graph does not take it. True: with something waiting; false: with none. */
  hasWaitingSuggestions?: boolean;
  page: number;
  pageSize: number;
  sort?: string;
  kind: AssetKind;
  parentId?: number;
  tableId?: number;
  linked?: LinkKind;
  dataType?: string;
  state?: AssetState;
};

export function listAssets(params: AssetListParams): Promise<AssetPage> {
  return jsonRequest(`/api/v1/assets?${buildQuery(params)}`);
}

export function getAsset(id: number): Promise<AssetDetail> {
  return jsonRequest(`/api/v1/assets/${id}`);
}

export function updateAssetMetadata(id: number, body: AssetMetadataRequest): Promise<void> {
  return voidRequest(`/api/v1/assets/${id}/metadata`, { method: "PUT", body: JSON.stringify(body) });
}

export function bulkUpdateAssetMetadata(
  body: AssetBulkMetadataRequest,
): Promise<Schemas["AssetBulkMetadataResponse"]> {
  return jsonRequest("/api/v1/assets/metadata", { method: "POST", body: JSON.stringify(body) });
}

export function listAssetLinks(id: number): Promise<Schemas["LinkList"]> {
  return jsonRequest(`/api/v1/assets/${id}/links`);
}

export function listAssetEvents(id: number, page: number, pageSize: number): Promise<AssetEventPage> {
  return jsonRequest(`/api/v1/assets/${id}/events?${buildQuery({ page, pageSize })}`);
}

export function listAssetDuplicateCandidates(id: number): Promise<Schemas["AssetList"]> {
  return jsonRequest(`/api/v1/assets/${id}/duplicate-candidates`);
}

export function listDuplicateCandidates(params: {
  page: number;
  pageSize: number;
  q?: string;
  databaseId?: number;
}): Promise<DuplicateCandidatePage> {
  return jsonRequest(`/api/v1/duplicate-candidates?${buildQuery(params)}`);
}

export function getLink(id: number): Promise<Link> {
  return jsonRequest(`/api/v1/links/${id}`);
}

export function createLink(body: LinkRequest): Promise<Link> {
  return jsonRequest("/api/v1/links", { method: "POST", body: JSON.stringify(body) });
}

export function updateLink(id: number, body: Schemas["LinkUpdateRequest"]): Promise<void> {
  return voidRequest(`/api/v1/links/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export function deleteLink(id: number): Promise<void> {
  return voidRequest(`/api/v1/links/${id}`, { method: "DELETE" });
}
