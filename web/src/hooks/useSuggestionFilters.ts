import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { getAsset } from "../api/assets";
import { getIntegrationClient } from "../api/integrationClients";
import { isAdmin } from "../api/session";
import { ApiError } from "../api/http";
import type { SuggestionFilters, SuggestionStatus } from "../api/suggestions";
import { SUGGESTION_FIELDS, withoutOrphanSchema, type Pin } from "../utils/filterFields";
import type { Values } from "../utils/viewAddress";
import { useViewFilters } from "./useViewFilters";

export type { Pin };

/** The settings namespace of the page. */
export const SUGGESTIONS_SETTINGS_KEY = "suggestions";

type SuggestionValues = Values<typeof SUGGESTION_FIELDS>;

/**
 * What the status allows: a condition is only judged for what waits, and what waits has no decision time to be ordered by (the
 * overview's banner forgets the status and not the sort, and an address can say anything). Both are set back, not sent.
 */
function normalize(values: SuggestionValues): SuggestionValues {
  let next = withoutOrphanSchema(values);
  if (next.status !== "PENDING" && next.condition !== null) next = { ...next, condition: null };
  if (next.status === "PENDING" && next.sort.field === "decidedAt") next = { ...next, sort: SUGGESTION_FIELDS.sort.initial };
  return next;
}

/** What an asset is called, asked of the API: the name of a pin that came from an address is never read from the address. */
function useAssetPath(id: number | null) {
  const query = useQuery({
    // The key of the asset page and the graph's focus: one answer for all of them.
    queryKey: ["assets", "detail", id],
    queryFn: () => getAsset(id ?? 0),
    enabled: id !== null,
  });
  return {
    path: query.data?.asset.path,
    // A 404 of a fetch that is over: an answer that is being fetched again is not yet what is true.
    gone: !query.isFetching && query.error instanceof ApiError && query.error.status === 404,
    loading: query.isFetching,
  };
}

/**
 * What a key is called, asked of the API for an administrator only (the route is theirs: another person would be refused, and the
 * refusal audited). Used for a key that nothing in the list names, such as one that has suggested nothing that still waits.
 */
function useKeyName(id: number | null) {
  const asked = id !== null && isAdmin();
  const query = useQuery({ queryKey: ["integrationClients", "detail", id], queryFn: () => getIntegrationClient(id ?? 0), enabled: asked, retry: false });
  return {
    name: query.data?.name,
    gone: !query.isFetching && query.error instanceof ApiError && query.error.status === 404,
    loading: asked && query.isFetching,
  };
}

/**
 * The filter set of the suggestions list: in the page's address and remembered (`useViewFilters`), the text debounced, and handed
 * to the API as `filters`. The status is always sent (the list shows what waits unless told otherwise); the condition is only judged
 * for what waits. `narrowed` counts the filters other than the status, which decides what an empty list says.
 *
 * **A pin is an id in the address and a name from the API.** The table, the asset and the key a list was narrowed to show their
 * name on the chip and in the "Decide all" dialog: a name from a link would be somebody else's word above a button that decides.
 * A pin's name is the one the person's own click gave it (remembered), else the API's (`getAsset`; for a key the rows the list
 * answered with, else, for an administrator, `getIntegrationClient`), else none: the chip then says `#id`, which is no name at
 * all. An asset or a key the API does not know is dropped.
 */
export function useSuggestionFilters() {
  const view = useViewFilters(SUGGESTIONS_SETTINGS_KEY, SUGGESTION_FIELDS, normalize);
  const { applied, remembered, drop } = view;
  const [learned, setLearned] = useState<Record<number, string>>({});

  // Whom the API has to be asked about: a pin whose name nobody gave (the person's own click, remembered) in this browser.
  const unnamed = (pin: Pin | null, kept: Pin | null) =>
    pin !== null && pin.label === "" && !(kept?.id === pin.id && kept.label !== "") ? pin.id : null;
  const tableId = unnamed(applied.table, remembered.table);
  const assetId = unnamed(applied.asset, remembered.asset);
  const clientId = unnamed(applied.client, remembered.client);
  const tableName = useAssetPath(tableId);
  const assetName = useAssetPath(assetId);
  // The two ends of a line of the graph's suggested links are named by the API alone: nothing remembers a name for them.
  const fromName = useAssetPath(applied.linkFrom?.id ?? null);
  const toName = useAssetPath(applied.linkTo?.id ?? null);
  // The rows of the list name a key too, and they come with the list: the API is asked only for what they leave unnamed.
  const learnedName = applied.client ? learned[applied.client.id] : undefined;
  const keyName = useKeyName(learnedName === undefined ? clientId : null);
  useEffect(() => {
    if (tableName.gone) drop({ table: null });
    // drop is a new function at every render; what decides is the answer about this asset.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tableName.gone, tableId]);
  useEffect(() => {
    if (assetName.gone) drop({ asset: null });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [assetName.gone, assetId]);

  useEffect(() => {
    if (fromName.gone) drop({ linkFrom: null });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fromName.gone, applied.linkFrom?.id]);
  useEffect(() => {
    if (toName.gone) drop({ linkTo: null });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [toName.gone, applied.linkTo?.id]);

  useEffect(() => {
    if (keyName.gone) drop({ client: null });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [keyName.gone, clientId]);

  const named = (pin: Pin | null, kept: Pin | null, found: string | undefined): Pin | null =>
    pin === null ? null : { id: pin.id, label: pin.label || (kept?.id === pin.id ? kept.label : "") || found || "" };
  const table = named(applied.table, remembered.table, tableName.path);
  const asset = named(applied.asset, remembered.asset, assetName.path);
  const client = named(applied.client, remembered.client, learnedName ?? keyName.name);
  const linkFrom = named(applied.linkFrom, null, fromName.path);
  const linkTo = named(applied.linkTo, null, toName.path);

  const filters = view.params<SuggestionFilters>() as SuggestionFilters;
  const waiting = applied.status === "PENDING";
  const narrowed = view.activeCount - (waiting ? 0 : 1);

  // A pin that is remembered carries the name it has now, so it is not asked for again.
  const set = (patch: Partial<SuggestionValues>) => view.set({ table, asset, client, ...patch });

  return {
    filters,
    narrowed,
    activeCount: view.activeCount,
    typing: view.typing,
    link: view.link,
    saved: view.saved,
    drop: view.drop,
    q: view.values.q,
    setQ: (q: string) => view.set({ q }),
    status: applied.status,
    setStatus: (status: SuggestionStatus) => set({ status }),
    kind: applied.kind,
    setKind: (kind: SuggestionValues["kind"]) => set({ kind }),
    condition: applied.condition,
    setCondition: (condition: SuggestionValues["condition"]) => set({ condition }),
    databaseId: applied.databaseId,
    schemaId: applied.schemaId,
    /** A schema belongs to one database, so choosing another database forgets the schema. */
    setDatabaseId: (databaseId: number | null) => set({ databaseId, schemaId: null }),
    setSchemaId: (schemaId: number | null) => set({ schemaId }),
    sort: applied.sort,
    // The sort is the view's own state: the pins stay out of it, so a click on a header is no change of a filter.
    setSort: (sort: SuggestionValues["sort"]) => view.set({ sort }),
    table,
    setTable: (pin: Pin | null) => set({ table: pin }),
    asset,
    setAsset: (pin: Pin | null) => set({ asset: pin }),
    client,
    setClient: (pin: Pin | null) => set({ client: pin }),
    /** The suggested links of one line of the graph: where they start and end, their kind, and whether they add or remove. */
    linkFrom,
    setLinkFrom: (pin: Pin | null) => set({ linkFrom: pin }),
    linkTo,
    setLinkTo: (pin: Pin | null) => set({ linkTo: pin }),
    linkKind: applied.linkKind,
    setLinkKind: (linkKind: SuggestionValues["linkKind"]) => set({ linkKind }),
    linkAction: applied.linkAction,
    setLinkAction: (linkAction: SuggestionValues["linkAction"]) => set({ linkAction }),
    /** A pin whose name the API is still being asked for: nothing is decided about a set the person cannot yet name. */
    resolving: tableName.loading || assetName.loading || keyName.loading || fromName.loading || toName.loading,
    /** The key of a pin is named by the rows the list answers with (they say whom they are from), before the API is asked. */
    learnKeys: (rows: ReadonlyArray<{ client: { id: number; name: string } }> | undefined) => {
      const pinned = applied.client?.id;
      const row = rows?.find((candidate) => candidate.client.id === pinned);
      if (row && learned[row.client.id] !== row.client.name) setLearned((current) => ({ ...current, [row.client.id]: row.client.name }));
    },
    clear: view.clear,
  };
}

export type SuggestionFilterState = ReturnType<typeof useSuggestionFilters>;
