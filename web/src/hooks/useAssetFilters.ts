import { useMemo } from "react";
import { useDebouncedValue } from "@mantine/hooks";
import {
  DATA_ORIGINS,
  TABLE_TYPES,
  type AssetFilters,
  type DataOrigin,
  type TableType,
} from "../api/assets";
import { isFilterText, isOneOfOrNull, isStringArray, removeStored, useStoredState, writeStoredJson } from "./useStoredState";

const isIdOrNull = (value: unknown): value is number | null => value === null || Number.isInteger(value);

/** The owner filter's choice that stands for "without an owner": an owner's key never has an underscore. */
export const NO_OWNER = "_none";

// A key, as long as the server accepts one.
const isOwnerChoice = (value: unknown): value is string | null =>
  value === null || (typeof value === "string" && value !== "" && value.length <= 63);

/** For a link to a list that should open unfiltered (an overview tile showing its total): forgets the view's remembered filters. */
export function clearFilters(settingsKey: string) {
  removeStored(`${settingsKey}.filter.`);
}

/** For a link to a list: the page opens showing exactly what carries the classification, whatever it was filtered by before. */
export function presetClassification(settingsKey: string, classificationKey: string) {
  clearFilters(settingsKey);
  writeStoredJson(`${settingsKey}.filter.classification`, [classificationKey]);
}

/** For a link to the tables nobody answers for: the page opens showing exactly those, whatever it was filtered by before. */
export function presetNoOwner(settingsKey: string) {
  clearFilters(settingsKey);
  writeStoredJson(`${settingsKey}.filter.owner`, NO_OWNER);
}

/**
 * The catalog filter set the asset lists, the explorer and the graph share: persisted per view, the text debounced, and handed
 * to the API as `filters`. `AssetFilterPanel` renders it.
 */
export function useAssetFilters(settingsKey: string) {
  const [q, setQ] = useStoredState(`${settingsKey}.filter.q`, "", isFilterText);
  const [databaseId, setDatabase] = useStoredState<number | null>(`${settingsKey}.filter.databaseId`, null, isIdOrNull);
  const [schemaId, setSchemaId] = useStoredState<number | null>(`${settingsKey}.filter.schemaId`, null, isIdOrNull);
  const [classification, setClassification] = useStoredState<string[]>(
    `${settingsKey}.filter.classification`,
    [],
    isStringArray,
  );
  const [coverage, setCoverage] = useStoredState<"unclassified" | null>(
    `${settingsKey}.filter.coverage`,
    null,
    isOneOfOrNull(["unclassified"]),
  );
  // An owner's key, NO_OWNER, or null for any. A key whose owner is gone stays until it is cleared: the panel shows it.
  const [owner, setOwner] = useStoredState<string | null>(`${settingsKey}.filter.owner`, null, isOwnerChoice);
  const [origin, setOrigin] = useStoredState<DataOrigin | null>(
    `${settingsKey}.filter.origin`,
    null,
    isOneOfOrNull(DATA_ORIGINS),
  );
  const [described, setDescribed] = useStoredState<"yes" | "no" | null>(
    `${settingsKey}.filter.described`,
    null,
    isOneOfOrNull(["yes", "no"]),
  );
  const [tableType, setTableType] = useStoredState<TableType | null>(
    `${settingsKey}.filter.tableType`,
    null,
    isOneOfOrNull(TABLE_TYPES),
  );
  const [debouncedQ] = useDebouncedValue(q.trim(), 300);

  const filters: AssetFilters = useMemo(
    () => ({
      q: debouncedQ || undefined,
      databaseId: databaseId ?? undefined,
      schemaId: schemaId ?? undefined,
      classification: coverage === null && classification.length > 0 ? classification : undefined,
      unclassified: coverage === "unclassified" ? true : undefined,
      owner: owner !== null && owner !== NO_OWNER ? [owner] : undefined,
      unowned: owner === NO_OWNER ? true : undefined,
      origin: origin ?? undefined,
      described: described === null ? undefined : described === "yes",
      tableType: tableType ?? undefined,
    }),
    [debouncedQ, databaseId, schemaId, classification, coverage, owner, origin, described, tableType],
  );
  const activeCount = [
    q.trim() !== "",
    databaseId !== null,
    schemaId !== null,
    coverage !== null || classification.length > 0,
    owner !== null,
    origin !== null,
    described !== null,
    tableType !== null,
  ].filter(Boolean).length;

  return {
    filters,
    activeCount,
    q,
    setQ,
    databaseId,
    /** A schema belongs to one database, so choosing another database forgets the schema. */
    setDatabaseId: (id: number | null) => {
      setDatabase(id);
      setSchemaId(null);
    },
    schemaId,
    setSchemaId,
    classification,
    setClassification,
    coverage,
    setCoverage,
    owner,
    setOwner,
    origin,
    setOrigin,
    described,
    setDescribed,
    tableType,
    setTableType,
    clear: () => {
      setQ("");
      setDatabase(null);
      setSchemaId(null);
      setClassification([]);
      setCoverage(null);
      setOwner(null);
      setOrigin(null);
      setDescribed(null);
      setTableType(null);
    },
  };
}

export type AssetFilterState = ReturnType<typeof useAssetFilters>;
