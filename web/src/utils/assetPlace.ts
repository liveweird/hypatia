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
 * The dotted path of the place an asset sits in (its path minus its own name); empty for a root, and null when the path does not end in
 * the name (a rename that has not reached the path), where nothing can be cut off. A name that holds a dot is quoted in the path.
 */
function parentPath(ref: { name: string; path: string }): string | null {
  const quoted = `"${ref.name.replaceAll('"', '""')}"`;
  if (ref.path === ref.name || ref.path === quoted) return "";
  for (const own of [ref.name, quoted]) {
    const suffix = `.${own}`;
    if (ref.path.endsWith(suffix)) return ref.path.slice(0, -suffix.length);
  }
  return null;
}

/**
 * Where a reference sits, without the asset itself: the dotted path minus its last name, shown as `database / schema / table`.
 * A path with a quote left in it is shown as it is, because its dots cannot be told apart; one that does not end in the name whole.
 */
export function refPlace(ref: { name: string; path: string }): string {
  const parent = parentPath(ref);
  if (parent === null) return ref.path;
  return parent.includes('"') ? parent : parent.replaceAll(".", " / ");
}
