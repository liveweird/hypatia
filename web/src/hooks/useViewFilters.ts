import { useEffect, useMemo, useRef, useState } from "react";
import { useDebouncedValue } from "@mantine/hooks";
import { useLocation, useNavigate, useNavigationType } from "react-router-dom";
import {
  activeFilters,
  buildSearch,
  inDrawer,
  isFiltered,
  isRemembered,
  paramsOf,
  readAddress,
  resolveValues,
  sameOf,
  sameValue,
  type FieldSet,
  type ParamGroup,
  type Params,
  type Values,
} from "../utils/viewAddress";
import { savedStateOf, type SavedState } from "../utils/savedFilterParams";
import { readStoredJson, writeStoredJson } from "./useStoredState";

/** The link to the view as it is, and what was left out of the link that opened it. */
export type ViewLink = {
  /** The absolute address of the applied view (never a half-typed text). */
  href: string;
  /** Part of the address that opened the view was not a value (or no longer is), so it was left out. */
  note: boolean;
  dismissNote: () => void;
};

export type ViewFilters<F extends FieldSet> = {
  /** As on screen: a text box holds what is typed, everything else what is applied. */
  values: Values<F>;
  /** What the page asks the API with: the text after its debounce. */
  applied: Values<F>;
  /** What the person remembers for the view. */
  remembered: Values<F>;
  /** A change by the person: shown, written to the address, remembered. A text box is applied after the debounce. */
  set: (patch: Partial<Values<F>>) => void;
  /** A change nobody asked for (a value that no longer exists): shown and written to the address, and remembered only where the address did not bring it. */
  drop: (patch: Partial<Values<F>>) => void;
  /** Every filter of the drawer back to its default (the view's own state, the sort, and a filter outside the drawer stay). */
  clear: () => void;
  /** The request parameters the fields stand for. */
  params: <P extends object = Params>(group?: ParamGroup | "all") => Partial<P>;
  activeCount: number;
  /** Typed text that is not applied yet. */
  typing: boolean;
  /** The values come from an address somebody wrote, and nothing was changed by the person since. */
  fromAddress: boolean;
  link: ViewLink;
  /** The view as saved filters keep it, and how one compares with what is on screen. */
  saved: SavedState;
};

function readRemembered<F extends FieldSet>(fields: F, settingsKey: string): Values<F> {
  const out: Record<string, unknown> = {};
  for (const [key, field] of Object.entries(fields)) {
    let value = field.initial;
    if (field.stored !== null) {
      const raw = readStoredJson(`${settingsKey}.${field.stored}`);
      const candidate = field.readStored ? field.readStored(raw) : raw;
      if (candidate !== undefined && field.valid(candidate)) value = candidate;
    }
    out[key] = field.typed && typeof value === "string" ? value.trim() : value;
  }
  return out as Values<F>;
}

function writeRemembered<F extends FieldSet>(fields: F, settingsKey: string, values: Values<F>, only?: readonly string[]) {
  for (const [key, field] of Object.entries(fields)) {
    if (field.stored === null || (only !== undefined && !only.includes(key))) continue;
    const path = `${settingsKey}.${field.stored}`;
    writeStoredJson(path, field.writeStored ? field.writeStored(readStoredJson(path), values[key]) : values[key]);
  }
}

/** The text boxes of a set. */
const typedKeys = (fields: FieldSet) => Object.keys(fields).filter((key) => fields[key].typed);

/**
 * The filters and the sort order of a view, in the page's address and in what the person remembers. The address is the source of
 * truth of what the page shows, so a link, the back button and a link inside the page all show what their address says:
 *
 * - An address with any filter (or the marker that says there are none) is EXACTLY those filters, what it leaves out is the default,
 *   and what is remembered is not touched, not overwritten, until the person changes something: then what is on screen becomes what is
 *   remembered. An address with none opens with the remembered ones, and is then written to follow them.
 * - The address follows changes (replacing the entry, so no history per keystroke; typed text after the debounce, page and page size
 *   stay out). Parameters that are not the view's stay as they are.
 * - What is in an address is judged by the fields, as what is remembered is. A value that is not one is left out and said once
 *   (`link.note`); one that no longer exists (a deleted database) is left out by `drop`.
 */
export function useViewFilters<F extends FieldSet>(
  settingsKey: string,
  fields: F,
  normalize?: (values: Values<F>) => Values<F>,
): ViewFilters<F> {
  const location = useLocation();
  const navigationType = useNavigationType();
  const navigate = useNavigate();
  const search = location.search;
  const searchParams = useMemo(() => new URLSearchParams(search), [search]);
  // The page's own address with another search: replaces the entry, so a keystroke or a click is no step of the history. What the
  // entry carries (which saved filters are open) stays with it; a link or another entry brings its own, or none.
  const replaceSearch = (next: string) => navigate({ pathname: location.pathname, search: next }, { replace: true, state: location.state });

  const read = useMemo(() => readAddress(fields, search), [fields, search]);
  const [remembered, setRemembered] = useState(() => readRemembered(fields, settingsKey));
  const resolved = useMemo(() => {
    const raw = resolveValues(fields, read, remembered);
    const values = normalize ? normalize(raw) : raw;
    // What the address brought and the rules of the view then took out.
    const refused = Object.keys(fields).filter((key) => key in read.values && !sameValue(values[key], raw[key]));
    return { values, refused: read.invalid.length + refused.length };
  }, [fields, read, remembered, normalize]);
  const applied = resolved.values;

  // Text boxes: what is typed shows at once, the address and the request follow after the debounce.
  const texts = useMemo(() => typedKeys(fields), [fields]);
  const [typed, setTyped] = useState<Record<string, string>>(() => Object.fromEntries(texts.map((key) => [key, String(applied[key])])));
  const typedJson = JSON.stringify(texts.map((key) => (typed[key] ?? "").trim()));
  const [debouncedJson] = useDebouncedValue(typedJson, 300);
  const appliedJson = JSON.stringify(texts.map((key) => applied[key]));
  // Where the values came from. A new entry that is not our own replace (a link, back, forward) starts again from its address.
  const [session, setSession] = useState(() => ({ key: location.key, fromAddress: read.carries, note: resolved.refused > 0 }));
  if (session.key !== location.key) {
    if (navigationType === "REPLACE") {
      setSession({ ...session, key: location.key });
    } else {
      setSession({ key: location.key, fromAddress: read.carries, note: resolved.refused > 0 });
      // What was typed belongs to the view that was left: the text is the address's, and the debounce has nothing of the old text to commit.
      setTyped(Object.fromEntries(texts.map((key) => [key, String(applied[key])])));
    }
  }

  const hasRemembered = isRemembered(fields);
  function go(values: Values<F>, rememberedNow: Values<F>) {
    const marker = hasRemembered && isFiltered(fields, rememberedNow) && !isFiltered(fields, values);
    replaceSearch(buildSearch(searchParams, fields, values, marker, rememberedNow));
  }

  // Two changes in one go (two effects dropping what is gone) each build on the other's result, not on the screen they both saw.
  const pending = useRef<Values<F> | null>(null);
  useEffect(() => {
    pending.current = null;
  }, [search]);

  /**
   * `by` the person ("user") or because something is no longer so ("auto"). What is remembered:
   * - from an address, nothing, until the person changes a filter to ANOTHER VALUE than the one on screen: then all of what is on
   *   screen (not the keys the caller happened to pass), except view state marked `ownChangeOnly`. A change of the view's own
   *   state alone (the sort) writes only that;
   * - otherwise what was changed, and what a rule of the view changed along with it. Not the rest: another tab may have remembered
   *   something since this one was opened.
   */
  function commit(patch: Partial<Values<F>>, by: "user" | "auto") {
    const base = pending.current ?? applied;
    const raw = { ...base, ...patch } as Values<F>;
    const next = normalize ? normalize(raw) : raw;
    pending.current = next;
    const touched = Object.keys(patch);
    const changesFilter = by === "user" && touched.some((key) => fields[key].filter && !sameOf(fields[key], patch[key], base[key]));
    let writes: readonly string[];
    if (!session.fromAddress) writes = Object.keys(fields).filter((key) => touched.includes(key) || !sameValue(next[key], raw[key]));
    else if (changesFilter) writes = Object.keys(fields).filter((key) => touched.includes(key) || !fields[key].ownChangeOnly);
    else writes = by === "user" ? touched.filter((key) => !fields[key].filter) : [];
    let rememberedNow = remembered;
    if (writes.length > 0) {
      writeRemembered(fields, settingsKey, next, writes);
      // Only what is stored is remembered. A value that is not (a focus, a picked column) would be applied again, from here, in the
      // render before the new address is there, and written back into it.
      const kept = writes.filter((key) => fields[key].stored !== null);
      rememberedNow = { ...remembered, ...Object.fromEntries(kept.map((key) => [key, next[key]])) } as Values<F>;
      setRemembered(rememberedNow);
    }
    if (session.fromAddress && changesFilter) setSession((current) => ({ ...current, fromAddress: false, note: false }));
    go(next, rememberedNow);
  }

  // The address follows what is remembered when it said nothing, and is made canonical (what is not a value, and a value written
  // another way, go).
  const wanted = buildSearch(
    searchParams,
    fields,
    applied,
    hasRemembered && isFiltered(fields, remembered) && !isFiltered(fields, applied),
    remembered,
  );
  useEffect(() => {
    if (wanted !== search) replaceSearch(wanted);
    // replaceSearch is a new function at every render; what decides is the address.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [wanted, search]);

  const latest = useRef({ applied, remembered, commit, typed });
  useEffect(() => {
    latest.current = { applied, remembered, commit, typed };
  });
  // The text the debounce itself wrote, until the address has come back with it.
  const written = useRef<Record<string, string>>({});
  // What is remembered and the view's rules no longer allow (a sort by a decision time of what waits) is brought in line. Only where
  // nothing came from an address: an address does not touch what is remembered.
  const addressSaysNothing = !read.carries && read.invalid.length === 0 && Object.keys(read.values).length === 0;
  const bringInLine = addressSaysNothing && !session.fromAddress && Object.keys(fields).some((key) => !sameValue(applied[key], remembered[key]));
  useEffect(() => {
    if (!bringInLine) return;
    const { applied: now, remembered: kept, commit: change } = latest.current;
    const differing = Object.keys(fields).filter((key) => !sameValue(now[key], kept[key]));
    change(Object.fromEntries(differing.map((key) => [key, now[key]])) as Partial<Values<F>>, "auto");
    // The fields are the view's; what decides is whether the screen differs from what is remembered.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [bringInLine]);

  useEffect(() => {
    // An address that says another text than the one typed (back, a link) replaces the text. The text the debounce wrote itself is
    // the one that was typed, so it never does.
    const adopt: Record<string, string> = {};
    for (const key of texts) {
      const own = written.current[key];
      delete written.current[key];
      const now = latest.current.applied[key] as string;
      if (now !== own && now !== (latest.current.typed[key] ?? "").trim()) adopt[key] = now;
    }
    // eslint-disable-next-line react-hooks/set-state-in-effect -- the text box mirrors an address that changed under it (back, a link); the address is the external system
    if (Object.keys(adopt).length > 0) setTyped((current) => ({ ...current, ...adopt }));
    // eslint-disable-next-line react-hooks/exhaustive-deps -- only a change of the applied text counts
  }, [appliedJson]);
  useEffect(() => {
    const waiting = JSON.parse(debouncedJson) as string[];
    const patch: Record<string, string> = {};
    texts.forEach((key, index) => {
      if (waiting[index] !== latest.current.applied[key]) patch[key] = waiting[index];
    });
    if (Object.keys(patch).length === 0) return;
    Object.assign(written.current, patch);
    latest.current.commit(patch as Partial<Values<F>>, "user");
    // eslint-disable-next-line react-hooks/exhaustive-deps -- only the debounced text counts
  }, [debouncedJson]);

  const requests = useMemo(
    () => ({ all: paramsOf(fields, applied), asset: paramsOf(fields, applied, "asset"), own: paramsOf(fields, applied, "own") }),
    [fields, applied],
  );
  const values = { ...applied, ...typed } as Values<F>;
  const typing = texts.some((key) => (typed[key] ?? "").trim() !== applied[key]);

  const set = (patch: Partial<Values<F>>) => {
    const text: Record<string, string> = {};
    const rest: Record<string, unknown> = {};
    for (const [key, value] of Object.entries(patch)) {
      if (texts.includes(key)) text[key] = String(value);
      else rest[key] = value;
    }
    if (Object.keys(text).length > 0) setTyped((current) => ({ ...current, ...text }));
    if (Object.keys(rest).length > 0) commit(rest as Partial<Values<F>>, "user");
  };
  const initials = () => {
    const out: Record<string, unknown> = {};
    for (const [key, field] of Object.entries(fields)) if (inDrawer(field)) out[key] = field.initial;
    return out as Partial<Values<F>>;
  };
  const clear = () => {
    const blank = initials();
    setTyped((current) => ({ ...current, ...Object.fromEntries(texts.filter((key) => key in blank).map((key) => [key, ""])) }));
    commit(blank, "user");
  };
  const href = useMemo(() => {
    const url = new URL(location.pathname, window.location.origin);
    url.search = buildSearch(new URLSearchParams(), fields, applied, hasRemembered, true);
    return url.toString();
  }, [location.pathname, fields, applied, hasRemembered]);

  return {
    values,
    applied,
    remembered,
    set,
    drop: (patch) => {
      commit(patch, "auto");
      // Only a value an address brought can be said to be left out of a link.
      if (session.fromAddress) setSession((current) => ({ ...current, note: true }));
    },
    clear,
    params: <P extends object = Params>(group: ParamGroup | "all" = "all") => requests[group] as Partial<P>,
    activeCount: activeFilters(fields, applied),
    typing,
    fromAddress: session.fromAddress,
    link: { href, note: session.note, dismissNote: () => setSession((current) => ({ ...current, note: false })) },
    saved: savedStateOf(fields, applied, normalize),
  };
}
