import type { ParseKeys, TFunction } from "i18next";
import { formatDateTime } from "./relativeTime";
import { formatCount } from "./telemetryFormat";

// The names the server writes on the catalog figures (table groups and counted kinds, `StorageCollectors.kt`) in words. Literal
// key maps, never a template: `locales/unusedKeys.test.ts` sees only keys named in the source. A name a newer server adds that is
// not listed here reads as itself, so a figure is never blanked out.

const GROUP_KEYS: Record<string, ParseKeys> = {
  structure: "telemetry.catalog.group.structure",
  metadata: "telemetry.catalog.group.metadata",
  history: "telemetry.catalog.group.history",
  accounts: "telemetry.catalog.group.accounts",
  telemetry: "telemetry.catalog.group.telemetry",
};

const KIND_KEYS: Record<string, ParseKeys> = {
  databases: "telemetry.catalog.kind.databases",
  tables: "telemetry.catalog.kind.tables",
  columns: "telemetry.catalog.kind.columns",
  links: "telemetry.catalog.kind.links",
  classifications: "telemetry.catalog.kind.classifications",
  owners: "telemetry.catalog.kind.owners",
  suggestions_pending: "telemetry.catalog.kind.suggestions_pending",
  asset_events: "telemetry.catalog.kind.asset_events",
  sync_runs: "telemetry.catalog.kind.sync_runs",
};

/** A table group ("structure", "metadata", …) in words. */
export function catalogGroupName(name: string, t: TFunction): string {
  const key = GROUP_KEYS[name];
  return key === undefined ? name : t(key);
}

/** A counted kind ("tables", "asset_events", …) in words. */
export function catalogKindName(name: string, t: TFunction): string {
  const key = KIND_KEYS[name];
  return key === undefined ? name : t(key);
}

/**
 * A process in an accessible name (a table's): its instance and when it started, "stale" when it has stopped reporting. Two processes
 * can share an instance name (a container restarted in place), so the name alone would not tell their tables apart.
 */
export function processName(process: { instance: string; startedAt: number; stale: boolean }, t: TFunction, locale: string): string {
  const started = formatDateTime(process.startedAt, locale);
  return process.stale
    ? t("telemetry.processNameStale", { instance: process.instance, started })
    : t("telemetry.processName", { instance: process.instance, started });
}

/** "n of N" for a bounded thing (`format` renders both numbers); the bare dash when the figure was not measured. */
export function usageOf(
  t: TFunction,
  used: number | null | undefined,
  limit: number,
  format: (value: number | null | undefined) => string = formatCount,
): string {
  return used == null ? format(used) : t("telemetry.of", { used: format(used), limit: format(limit) });
}
