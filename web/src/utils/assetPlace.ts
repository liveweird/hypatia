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

/**
 * Where a reference sits, without the asset itself: the dotted path minus its last name, shown as `database / schema / table`.
 * A name that holds a dot is quoted in the path; a path with a quote left in it is shown as it is, because its dots cannot be told apart.
 */
export function refPlace(ref: { name: string; path: string }): string {
  const quoted = `"${ref.name.replaceAll('"', '""')}"`;
  if (ref.path === ref.name || ref.path === quoted) return "";
  for (const own of [ref.name, quoted]) {
    const suffix = `.${own}`;
    if (!ref.path.endsWith(suffix)) continue;
    const parent = ref.path.slice(0, -suffix.length);
    return parent.includes('"') ? parent : parent.replaceAll(".", " / ");
  }
  return ref.path;
}
