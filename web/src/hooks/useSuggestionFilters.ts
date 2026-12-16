import { useMemo } from "react";
import { useDebouncedValue } from "@mantine/hooks";
import {
  SUGGESTION_CONDITIONS,
  SUGGESTION_KINDS,
  SUGGESTION_STATUSES,
  type SuggestionCondition,
  type SuggestionFilters,
  type SuggestionKind,
  type SuggestionStatus,
} from "../api/suggestions";
import { clearFilters } from "./useAssetFilters";
import { isFilterText, isOneOf, isOneOfOrNull, useStoredState } from "./useStoredState";

/** The settings namespace of the page. */
export const SUGGESTIONS_SETTINGS_KEY = "suggestions";

const isIdOrNull = (value: unknown): value is number | null => value === null || Number.isInteger(value);

/** A table or a key the list was narrowed to from a row: its id for the API, its name for the chip that undoes it. */
export type Pin = { id: number; label: string };
const isPinOrNull = (value: unknown): value is Pin | null =>
  value === null ||
  (typeof value === "object" && Number.isInteger((value as Pin).id) && typeof (value as Pin).label === "string");

/** For a link to the list that should open on what waits: forgets every remembered filter, the status included (it defaults to waiting). */
export function showWaitingSuggestions() {
  clearFilters(SUGGESTIONS_SETTINGS_KEY);
}

/**
 * The filter set of the suggestions list: persisted, the text debounced, and handed to the API as `filters`. The status is always
 * sent (the list shows what waits unless told otherwise); the condition is only judged for what waits, so leaving that status
 * forgets it. `narrowed` counts the filters other than the status, which decides what an empty list says.
 */
export function useSuggestionFilters() {
  const key = SUGGESTIONS_SETTINGS_KEY;
  const [q, setQ] = useStoredState(`${key}.filter.q`, "", isFilterText);
  const [status, setStatus] = useStoredState<SuggestionStatus>(`${key}.filter.status`, "PENDING", isOneOf(SUGGESTION_STATUSES));
  const [kind, setKind] = useStoredState<SuggestionKind | null>(`${key}.filter.kind`, null, isOneOfOrNull(SUGGESTION_KINDS));
  const [condition, setCondition] = useStoredState<SuggestionCondition | null>(
    `${key}.filter.condition`,
    null,
    isOneOfOrNull(SUGGESTION_CONDITIONS),
  );
  const [databaseId, setDatabase] = useStoredState<number | null>(`${key}.filter.databaseId`, null, isIdOrNull);
  const [schemaId, setSchemaId] = useStoredState<number | null>(`${key}.filter.schemaId`, null, isIdOrNull);
  const [table, setTable] = useStoredState<Pin | null>(`${key}.filter.table`, null, isPinOrNull);
  const [client, setClient] = useStoredState<Pin | null>(`${key}.filter.client`, null, isPinOrNull);
  const [debouncedQ] = useDebouncedValue(q.trim(), 300);

  const waiting = status === "PENDING";
  const filters: SuggestionFilters = useMemo(
    () => ({
      status,
      kind: kind ?? undefined,
      condition: waiting ? (condition ?? undefined) : undefined,
      databaseId: databaseId ?? undefined,
      schemaId: schemaId ?? undefined,
      tableId: table?.id,
      clientId: client?.id,
      q: debouncedQ || undefined,
    }),
    [status, waiting, kind, condition, databaseId, schemaId, table, client, debouncedQ],
  );
  const narrowed = [
    q.trim() !== "",
    kind !== null,
    waiting && condition !== null,
    databaseId !== null,
    schemaId !== null,
    table !== null,
    client !== null,
  ].filter(Boolean).length;

  return {
    filters,
    narrowed,
    activeCount: narrowed + (waiting ? 0 : 1),
    q,
    setQ,
    status,
    setStatus: (next: SuggestionStatus) => {
      setStatus(next);
      if (next !== "PENDING") setCondition(null);
    },
    kind,
    setKind,
    condition,
    setCondition,
    databaseId,
    /** A schema belongs to one database, so choosing another database forgets the schema. */
    setDatabaseId: (id: number | null) => {
      setDatabase(id);
      setSchemaId(null);
    },
    schemaId,
    setSchemaId,
    table,
    setTable,
    client,
    setClient,
    clear: () => {
      setQ("");
      setStatus("PENDING");
      setKind(null);
      setCondition(null);
      setDatabase(null);
      setSchemaId(null);
      setTable(null);
      setClient(null);
    },
  };
}

export type SuggestionFilterState = ReturnType<typeof useSuggestionFilters>;
