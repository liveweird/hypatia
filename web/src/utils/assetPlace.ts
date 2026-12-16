import type { Asset } from "../api/assets";

/**
 * Where an asset sits, outermost first and without the asset itself: `database / schema / table`. A level an engine
 * lacks (a key-value store has no schemas) is skipped.
 */
export function assetPlace(asset: Pick<Asset, "kind" | "databaseName" | "schemaName" | "tableName">): string {
  if (asset.kind === "DATABASE") return "";
  const parts: Array<string | null> = [asset.databaseName];
  if (asset.kind === "TABLE" || asset.kind === "COLUMN") parts.push(asset.schemaName);
  if (asset.kind === "COLUMN") parts.push(asset.tableName);
  return parts.filter((part): part is string => part !== null && part !== "").join(" / ");
}
