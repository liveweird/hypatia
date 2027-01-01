// The filters and the view's own state as a saved filter keeps them: a copied link, decoded into its parameters
// (.claude/docs/web/filters-in-the-address.md "Saved filters"). Opening one is going to the same page with those parameters, so the
// address's own validators judge every value. What the server answers was written by somebody else (it keeps any well-formed
// parameter): only the parameters of the view's fields are taken, never what is not saved, and nothing of it says where to go.

import type { FilterParam } from "../api/savedFilters";
import {
  buildSearch,
  isRemembered,
  NO_FILTERS_PARAM,
  NO_FILTERS_VALUE,
  readAddress,
  resolveValues,
  sameOf,
  type FieldSet,
  type Values,
} from "./viewAddress";

export type SavedState = {
  /** What saving now keeps: what a copied link says, without what is never saved. */
  params: () => FilterParam[];
  /** Something on screen is not part of what saving keeps. */
  leftOut: boolean;
  /** The search part of the page's own address that shows these parameters. */
  searchOf: (params: readonly FilterParam[]) => string;
  /** Whether the screen shows these parameters, compared by their decoded values. */
  matches: (params: readonly FilterParam[]) => boolean;
};

/** Which saved filters the history entry says are open; the address and a copied link never say it. */
export function openedFilterOf(state: unknown): number | null {
  const id = (state as { savedFilter?: unknown } | null | undefined)?.savedFilter;
  return typeof id === "number" ? id : null;
}

export function savedStateOf<F extends FieldSet>(fields: F, applied: Values<F>, normalize?: (values: Values<F>) => Values<F>): SavedState {
  const entries = Object.entries(fields);
  const remembers = isRemembered(fields);

  function searchOf(params: readonly FilterParam[]): string {
    // A Set, so that no name (`constructor`) is one because every object has it.
    const known = new Set(entries.flatMap(([, field]) => (field.saved === false ? [] : field.params)));
    const address = new URLSearchParams();
    for (const { name, value } of params) {
      if (known.has(name) || (name === NO_FILTERS_PARAM && value === NO_FILTERS_VALUE)) address.append(name, value);
    }
    // Saved filters show exactly their filters: with none among them, what the person remembers must not take their place.
    if (remembers && !readAddress(fields, `?${address.toString()}`).carries) address.set(NO_FILTERS_PARAM, NO_FILTERS_VALUE);
    return `?${address.toString()}`;
  }

  return {
    params: () => {
      const kept = { ...applied } as Record<string, unknown>;
      for (const [key, field] of entries) if (field.saved === false) kept[key] = field.initial;
      const search = buildSearch(new URLSearchParams(), fields, kept as Values<F>, remembers, true);
      return [...new URLSearchParams(search)].map(([name, value]) => ({ name, value }));
    },
    leftOut: entries.some(([key, field]) => field.saved === false && !sameOf(field, applied[key], field.initial)),
    searchOf,
    matches: (params) => {
      const read = readAddress(fields, searchOf(params));
      // Something saved is no value any more: saving again makes it clean.
      if (read.invalid.length > 0) return false;
      // What is not said is the default, except the view's own state that is remembered (the sort, the graph's depth, the
      // classification lineage is coloured by): a page shows what the person has of it, also for filters saved before such a field
      // existed, so that is no difference.
      const unsaid = Object.fromEntries(
        entries.map(([key, field]) => [key, !field.filter && field.stored !== null ? applied[key] : field.initial]),
      ) as Values<F>;
      const raw = resolveValues(fields, read, unsaid);
      const shown = normalize ? normalize(raw) : raw;
      return entries.every(([key, field]) => field.saved === false || sameOf(field, applied[key], shown[key]));
    },
  };
}
