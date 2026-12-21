import { useCallback, useState } from "react";
import { DECISION_LIMIT, type Suggestion } from "../api/suggestions";

type Selection = {
  scope: string;
  /** What was selected, as it was last seen: the report of a decision names rows that are no longer on screen. */
  rows: ReadonlyMap<number, Suggestion>;
  /** The page those rows were last seen on, so that a row that left it can be told from one that is on another page. */
  shown: { key: string; ids: ReadonlySet<number> } | null;
  /** Something was not added because the limit was reached. */
  refused: boolean;
};

const none = (scope: string): Selection => ({ scope, rows: new Map(), shown: null, refused: false });

/**
 * The rows a person ticked, for one filter set (`scope`): another filter starts again, because the rows of another list are not on
 * screen and must not be decided unseen. Only rows that were on screen are ever in it (the rows of "decide all found" are not a selection: `useDecideAll` loads and counts its own), at most `DECISION_LIMIT`. It spans pages
 * (the caller says how many are on other pages). `rows` is the page that is on screen, with the `listKey` that says which page it is:
 * a row that was on this page and is not on it any more (decided, taken back, closed) leaves the selection, and the rest are refreshed.
 */
export function useSuggestionSelection({
  scope,
  listKey,
  rows,
}: {
  scope: string;
  listKey: string;
  rows: ReadonlyArray<Suggestion> | undefined;
}) {
  const [state, setState] = useState<Selection>(() => none(scope));
  const current = state.scope === scope ? state : none(scope);

  // The page that is on screen is news when its rows are new: what is selected and was on the page and is not any more leaves, the rest
  // is refreshed. Done while rendering, from the page the last render saw (no effect, no second render with stale rows).
  const [seen, setSeen] = useState<ReadonlyArray<Suggestion> | undefined>(undefined);
  if (rows && rows !== seen) {
    setSeen(rows);
    const ids = new Set(rows.map((row) => row.id));
    const byId = new Map(rows.map((row) => [row.id, row]));
    const left = current.shown?.key === listKey ? [...current.shown.ids].filter((id) => !ids.has(id)) : [];
    const kept = new Map<number, Suggestion>();
    for (const [id, row] of current.rows) if (!left.includes(id)) kept.set(id, byId.get(id) ?? row);
    setState({ ...current, rows: kept, shown: { key: listKey, ids } });
  }

  const change = useCallback(
    (edit: (rows: Map<number, Suggestion>) => boolean) =>
      setState((previous) => {
        const base = previous.scope === scope ? previous : none(scope);
        const next = new Map(base.rows);
        const refused = edit(next);
        return { ...base, rows: next, refused };
      }),
    [scope],
  );

  const set = useCallback(
    (picked: ReadonlyArray<Suggestion>, on: boolean) =>
      change((next) => {
        let refused = false;
        for (const row of picked) {
          if (!on) next.delete(row.id);
          else if (next.has(row.id)) next.set(row.id, row);
          else if (next.size < DECISION_LIMIT) next.set(row.id, row);
          else refused = true;
        }
        return refused;
      }),
    [change],
  );

  return {
    selected: [...current.rows.values()],
    has: (id: number) => current.rows.has(id),
    /** Ticks or unticks one row. */
    toggle: (row: Suggestion) => set([row], !current.rows.has(row.id)),
    /** Ticks all of these rows (as many as the limit allows), or unticks all of them. */
    set,
    /** Takes rows out, for the ones a decision settled. */
    remove: (ids: ReadonlyArray<number>) =>
      change((next) => {
        for (const id of ids) next.delete(id);
        return false;
      }),
    clear: () => setState(none(scope)),
    /** True when the last tick left rows out because 500 are selected. */
    refused: current.refused,
    full: current.rows.size >= DECISION_LIMIT,
  };
}
