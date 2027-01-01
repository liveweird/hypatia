// The filters and the sort order of a list page, as the page's address says them: the pure half (what a parameter is, how it is read
// from an address and written to one). `hooks/useViewFilters.ts` is the page's side. The parameter names are the API's own where it
// has one and are a PUBLIC, STABLE contract (.claude/docs/web/filters-in-the-address.md): a link somebody sent or bookmarked must keep
// opening what it opened.
//
// An address is written by somebody else, so every value is judged by the same `valid` as a remembered one (types, lists of
// values, lengths, number of values), anything that is not is dropped (never sent to the server), and nothing but an id ever
// stands for a thing of the catalog: a name is never read from an address.

import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { CLASSIFICATION_KEY_MAX, FILTER_LIST_MAX_ITEMS } from "./limits";
import { REGISTRY_KEY_PATTERN } from "./registryKey";

/** The parameter that says "this view has no filters", for a link that must open unfiltered where somebody remembers some. */
export const NO_FILTERS_PARAM = "filters";
export const NO_FILTERS_VALUE = "none";

/** What a parameter that is there but is not a value of its field decodes to. */
export const INVALID = Symbol("invalid");

type ParamValue = string | number | boolean | string[];
export type Params = Record<string, ParamValue>;
export type ParamGroup = "asset" | "own";

export type Field<T> = {
  /** The address parameters of the field. */
  readonly params: readonly string[];
  /** Where it is remembered, under the view's settings key (`filter.q`); null: not remembered. */
  readonly stored: string | null;
  readonly initial: T;
  /** Judges a remembered value and a decoded one alike. */
  valid(value: unknown): boolean;
  /** `undefined` when the address has none of its parameters, INVALID when it has them wrong. */
  decode(address: URLSearchParams): T | undefined | typeof INVALID;
  /** The parameters of a value; none for the initial one (only values different from the default appear), unless `full`: a copied link says it. */
  encode(value: T, full?: boolean): Array<[string, string]>;
  /** The request parameters it stands for, given every value of the view. */
  api?(value: T, all: Record<string, unknown>): Record<string, ParamValue | undefined>;
  /** A filter counts for "this address has filters"; the others (sort, level, a focus) are only the view's own state. */
  readonly filter: boolean;
  /**
   * A filter whose control is outside the Filters drawer (the graph's link kinds): the drawer neither counts it nor resets it
   * with "Clear all". For the address and the memory it is a filter like any other.
   */
  readonly outsideDrawer?: boolean;
  /**
   * The view's own state that a copied link always says, also at its default, so that the link shows the exact view whatever the
   * person who opens it remembers (the sort, the graph's level and depth). The live address leaves a default out.
   */
  readonly explicit: boolean;
  /**
   * View state that is remembered only when the person changes it itself: a change of a filter on an opened link, which takes
   * over all that is on screen, leaves it (how far a link's picture goes is the link's, not the person's).
   */
  readonly ownChangeOnly?: boolean;
  /**
   * A momentary narrowing that saved filters do not keep (`utils/savedFilterParams.ts`): it is not saved, not opened from a saved
   * filter and does not make one count as modified.
   */
  readonly saved?: false;
  /** Whether a value that is not the default is in force, for the count on the Filters button (a classification is not while "not classified" is). */
  inForce?(value: T, all: Record<string, unknown>): boolean;
  /** Two values of the field that are the same one, where `sameValue` is too strict (a pin is its id; its name is not part of it). */
  same?(a: T, b: T): boolean;
  /** Text typed into a box: what is typed is shown at once, what is applied (and written) follows the debounce. */
  readonly typed: boolean;
  readonly group: ParamGroup;
  /** How the remembered form is turned into a value and back, where it is not the value itself (the sort). */
  readStored?(raw: unknown): unknown;
  writeStored?(raw: unknown, value: T): unknown;
};

// A method-shorthand type is bivariant, which lets a `Field<number | null>` be a member of a `FieldSet`.
// eslint-disable-next-line @typescript-eslint/no-explicit-any -- the set holds fields of every value type
export type FieldSet = Record<string, Field<any>>;
export type Values<F extends FieldSet> = { [K in keyof F]: F[K] extends Field<infer T> ? T : never };

export const sameValue = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

export function defineField<T>(
  spec: Omit<Field<T>, "filter" | "typed" | "group" | "explicit"> & Partial<Pick<Field<T>, "filter" | "typed" | "group" | "explicit">>,
): Field<T> {
  return { filter: true, typed: false, group: "own", explicit: false, ...spec };
}

/** Whether two values of a field are the same. */
export const sameOf = <T>(field: Field<T>, a: T, b: T) => (field.same ? field.same(a, b) : sameValue(a, b));

/** The one value of a parameter: undefined when it is not there, INVALID when it is there twice. */
function one(address: URLSearchParams, name: string): string | undefined | typeof INVALID {
  const all = address.getAll(name);
  if (all.length === 0) return undefined;
  return all.length === 1 ? all[0] : INVALID;
}

const INT32_MAX = 2_147_483_647;
/** An id of the catalog as an address writes it: digits, no sign, no zero, within the contract's int32. */
const isId = (value: unknown): value is number => Number.isInteger(value) && (value as number) > 0 && (value as number) <= INT32_MAX;
const isIdText = (text: string) => /^[1-9]\d{0,9}$/.test(text) && Number(text) <= INT32_MAX;

type Options = { stored?: string | null; group?: ParamGroup; filter?: boolean };

/** Text the server takes as it is (`q`, `dataType`, `query`): at most `max` characters. */
export function textField(param: string, stored: string | null, { max = FILTER_TEXT_MAX_LENGTH, typed = true, ...rest }: { max?: number; typed?: boolean } & Pick<Options, "group" | "filter"> = {}) {
  const valid = (v: unknown): v is string => typeof v === "string" && v.length <= max;
  return defineField<string>({
    params: [param],
    stored,
    initial: "",
    valid,
    decode: (address) => {
      const text = one(address, param);
      return typeof text === "string" ? text.trim() : text;
    },
    encode: (value) => (value === "" ? [] : [[param, value]]),
    api: (value) => ({ [param]: value.trim() || undefined }),
    typed,
    ...rest,
  });
}

/** An id of the catalog, or none. */
export function idField(param: string, stored: string | null, rest: Pick<Options, "group" | "filter"> = {}) {
  return defineField<number | null>({
    params: [param],
    stored,
    initial: null,
    valid: (v) => v === null || isId(v),
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      return isIdText(text) ? Number(text) : INVALID;
    },
    encode: (value) => (value === null ? [] : [[param, String(value)]]),
    api: (value) => ({ [param]: value ?? undefined }),
    ...rest,
  });
}

/**
 * A thing of the catalog the list was narrowed to from a row: its id for the API, its name for the chip that undoes it. The address
 * carries only the id. A name written there would be somebody else's word above a "Decide all" button, so the label of a pin that
 * came from an address is empty until the API says what it is (`hooks/useSuggestionFilters.ts`).
 */
export type Pin = { id: number; label: string };
const isPin = (v: unknown): v is Pin => typeof v === "object" && v !== null && isId((v as Pin).id) && typeof (v as Pin).label === "string";

export function pinField(param: string, stored: string | null) {
  return defineField<Pin | null>({
    params: [param],
    stored,
    initial: null,
    valid: (v) => v === null || isPin(v),
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      return isIdText(text) ? { id: Number(text), label: "" } : INVALID;
    },
    encode: (value) => (value === null ? [] : [[param, String(value.id)]]),
    api: (value) => ({ [param]: value?.id }),
    same: (a, b) => a?.id === b?.id,
  });
}

/** One of a closed list of words, or none (or, with `initial`, that word when it is not there). */
export function choiceField<T extends string>(param: string, stored: string | null, values: readonly T[], rest: Pick<Options, "group" | "filter"> = {}) {
  return defineField<T | null>({
    params: [param],
    stored,
    initial: null,
    valid: (v) => v === null || values.includes(v as T),
    decode: (address) => {
      const text = one(address, param);
      return text === undefined || text === INVALID ? text : values.includes(text as T) ? (text as T) : INVALID;
    },
    encode: (value) => (value === null ? [] : [[param, value]]),
    api: (value) => ({ [param]: value ?? undefined }),
    ...rest,
  });
}

/** A word that has to be there (the status of a suggestion): the first of the list is what an address without it means. */
export function requiredChoiceField<T extends string>(param: string, stored: string, values: readonly T[]) {
  const initial = values[0];
  return defineField<T>({
    params: [param],
    stored,
    initial,
    valid: (v) => values.includes(v as T),
    decode: (address) => {
      const text = one(address, param);
      return text === undefined || text === INVALID ? text : values.includes(text as T) ? (text as T) : INVALID;
    },
    encode: (value) => (value === initial ? [] : [[param, value]]),
    api: (value) => ({ [param]: value }),
  });
}

/** "yes" / "no" / any, written as the API's boolean (`described=true`). */
export function triStateField(param: string, stored: string | null, rest: Pick<Options, "group"> = {}) {
  return defineField<"yes" | "no" | null>({
    params: [param],
    stored,
    initial: null,
    valid: (v) => v === null || v === "yes" || v === "no",
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      return text === "true" ? "yes" : text === "false" ? "no" : INVALID;
    },
    encode: (value) => (value === null ? [] : [[param, value === "yes" ? "true" : "false"]]),
    api: (value) => ({ [param]: value === null ? undefined : value === "yes" }),
    ...rest,
  });
}

/** On or off; only "on" is written (`linkedOnly=true`). */
export function flagField(param: string, stored: string | null) {
  return defineField<boolean>({
    params: [param],
    stored,
    initial: false,
    valid: (v) => typeof v === "boolean",
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      return text === "true" ? true : text === "false" ? false : INVALID;
    },
    encode: (value) => (value ? [[param, "true"]] : []),
    api: (value) => ({ [param]: value || undefined }),
  });
}

/** A key of a classification or an owner, as long as the contract says (`maxLength`; both are 63). */
export const isKey = (value: unknown): value is string => typeof value === "string" && value !== "" && value.length <= CLASSIFICATION_KEY_MAX;

/**
 * The key of a registry entry that is the view's own state (the classification the lineage is coloured by): one value that is a
 * key, or none. Remembered only where `stored` says under what, and no parameter of a request. Only a key's own characters get this
 * far, so only they reach the screen; whether the catalog has such an entry is not judged here.
 */
export function keyField(param: string, stored: string | null = null) {
  const isRegistryKey = (value: unknown): value is string => isKey(value) && REGISTRY_KEY_PATTERN.test(value);
  return defineField<string | null>({
    params: [param],
    stored,
    initial: null,
    valid: (v) => v === null || isRegistryKey(v),
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      return isRegistryKey(text) ? text : INVALID;
    },
    encode: (value) => (value === null ? [] : [[param, value]]),
    filter: false,
  });
}

/**
 * A switch of the view that is not a filter (the graph's suggested links): remembered, in the address like the level and the depth
 * (`filter: false`, so a link that has only it still opens with the person's filters), and said by a copied link either way, so that
 * the link shows the exact view whatever the reader remembers. Only "on" is written to the live address.
 */
export function viewFlagField(param: string, stored: string | null) {
  return defineField<boolean>({
    params: [param],
    stored,
    initial: false,
    valid: (v) => typeof v === "boolean",
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      return text === "true" ? true : text === "false" ? false : INVALID;
    },
    encode: (value, full) => (value || full ? [[param, String(value)]] : []),
    filter: false,
    explicit: true,
  });
}

/** A list written as the parameter repeated (`classification=pii&classification=gdpr`); `isItem` judges each value. */
export function listField<T extends string>(param: string, stored: string | null, isItem: (v: unknown) => v is T, rest: Pick<Options, "group"> = {}) {
  const valid = (v: unknown): v is T[] => Array.isArray(v) && v.length <= FILTER_LIST_MAX_ITEMS && v.every(isItem);
  return defineField<T[]>({
    params: [param],
    stored,
    initial: [],
    valid,
    decode: (address) => {
      const all = address.getAll(param);
      if (all.length === 0) return undefined;
      return valid(all) ? [...new Set(all)] : INVALID;
    },
    encode: (value) => value.map((entry) => [param, entry]),
    api: (value) => ({ [param]: value.length > 0 ? value : undefined }),
    ...rest,
  });
}

/**
 * Ids as the parameter repeated, each once, in the order given, and at most `max` of them: the view's own state (the tables of the
 * lineage opened one by one). Not remembered and no parameter the field makes for a request.
 */
export function idListField(param: string, max: number) {
  return defineField<number[]>({
    params: [param],
    stored: null,
    initial: [],
    valid: (v) => Array.isArray(v) && v.length <= max && v.every(isId),
    decode: (address) => {
      const all = address.getAll(param);
      if (all.length === 0) return undefined;
      return all.length <= max && all.every(isIdText) ? [...new Set(all.map(Number))] : INVALID;
    },
    encode: (value) => value.map((id) => [param, String(id)]),
    filter: false,
  });
}

/** A number of a closed list (the depth of the graph). */
export function numberChoiceField(param: string, stored: string | null, values: readonly number[], initial: number) {
  return defineField<number>({
    params: [param],
    stored,
    initial,
    valid: (v) => typeof v === "number" && values.includes(v),
    decode: (address) => {
      const text = one(address, param);
      if (text === undefined || text === INVALID) return text;
      const value = Number(text);
      return /^\d{1,3}$/.test(text) && values.includes(value) ? value : INVALID;
    },
    encode: (value, full) => (value === initial && !full ? [] : [[param, String(value)]]),
    api: (value) => ({ [param]: value }),
    filter: false,
    explicit: true,
  });
}

/** A word of a closed list that has an initial one (the level of the graph). */
export function viewChoiceField<T extends string>(param: string, stored: string | null, values: readonly T[], initial: T) {
  return defineField<T>({
    params: [param],
    stored,
    initial,
    valid: (v) => values.includes(v as T),
    decode: (address) => {
      const text = one(address, param);
      return text === undefined || text === INVALID ? text : values.includes(text as T) ? (text as T) : INVALID;
    },
    encode: (value, full) => (value === initial && !full ? [] : [[param, value]]),
    api: (value) => ({ [param]: value }),
    filter: false,
    explicit: true,
  });
}

type SortDir = "asc" | "desc";
export type Sort<F extends string> = { field: F; dir: SortDir };

/** The sort order as the API writes it: `name`, or `-name` for descending. Remembered next to the page size, as the list always did. */
export function sortField<F extends string>(fields: readonly F[], initial: F) {
  const start: Sort<F> = { field: initial, dir: "asc" };
  const isRecord = (raw: unknown): raw is Record<string, unknown> => typeof raw === "object" && raw !== null && !Array.isArray(raw);
  return defineField<Sort<F>>({
    params: ["sort"],
    stored: "paging",
    initial: start,
    valid: (v) => isRecord(v) && fields.includes(v.field as F) && (v.dir === "asc" || v.dir === "desc"),
    decode: (address) => {
      const text = one(address, "sort");
      if (text === undefined || text === INVALID) return text;
      const descending = text.startsWith("-");
      const name = descending ? text.slice(1) : text;
      return fields.includes(name as F) ? { field: name as F, dir: descending ? "desc" : "asc" } : INVALID;
    },
    encode: (value, full) => (sameValue(value, start) && !full ? [] : [["sort", `${value.dir === "desc" ? "-" : ""}${value.field}`]]),
    readStored: (raw) => {
      if (!isRecord(raw) || !fields.includes(raw.sortField as F)) return undefined;
      return { field: raw.sortField, dir: raw.sortDir === "desc" ? "desc" : "asc" };
    },
    writeStored: (raw, value) => ({ ...(isRecord(raw) ? raw : {}), sortField: value.field, sortDir: value.dir }),
    filter: false,
    explicit: true,
  });
}

const keysOf = <F extends FieldSet>(fields: F) => Object.keys(fields) as Array<keyof F & string>;

export type AddressRead<F extends FieldSet> = {
  /** The address has filters, or says it has none: what it leaves out is the default, whatever is remembered. */
  carries: boolean;
  /** What was there and valid. */
  values: Partial<Values<F>>;
  /** What was there and was not a value of its field. */
  invalid: Array<keyof F & string>;
};

export function readAddress<F extends FieldSet>(fields: F, search: string): AddressRead<F> {
  const address = new URLSearchParams(search);
  const values: Partial<Values<F>> = {};
  const invalid: Array<keyof F & string> = [];
  let carries = address.get(NO_FILTERS_PARAM) === NO_FILTERS_VALUE;
  for (const key of keysOf(fields)) {
    const field = fields[key];
    if (!field.params.some((name) => address.has(name))) continue;
    if (field.filter) carries = true;
    const decoded = field.decode(address);
    if (decoded === undefined) continue;
    if (decoded === INVALID || !field.valid(decoded)) invalid.push(key);
    else values[key] = decoded as Values<F>[typeof key];
  }
  return { carries, values, invalid };
}

/**
 * What the page shows: a value the address has; else, for a filter, the default when the address has filters (or says it has none)
 * and what is remembered when it has not. So an address with any filter is exactly those filters, and one with none is the person's
 * own view. The view's own state (the sort, the graph's level and depth) is not a filter: what an address does not say of it is what the
 * person remembers, also when the address carries filters. A copied link says it (`explicit`), so the link shows the exact view.
 */
export function resolveValues<F extends FieldSet>(fields: F, read: AddressRead<F>, remembered: Values<F>): Values<F> {
  const out = {} as Values<F>;
  for (const key of keysOf(fields)) {
    const field = fields[key];
    out[key] = key in read.values ? (read.values[key] as Values<F>[typeof key]) : read.carries && field.filter ? field.initial : remembered[key];
  }
  return out;
}

/** What an address says of the view's own state at its default: nothing, all of it, the listed fields, or what the remembered values need. */
type Full<F extends FieldSet> = boolean | string[] | Values<F>;

/** The parameters that make an address of the values, only those different from the default (and with `full`, the view's own state too). */
function encodeAll<F extends FieldSet>(fields: F, values: Values<F>, full: Full<F> = false) {
  const out: Array<[string, string]> = [];
  let filtered = false;
  for (const key of keysOf(fields)) {
    const field = fields[key];
    // `full`: a copied link says the view's own state always; a link of the application the fields it lists, and no other; the live
    // address only where leaving it out would show another one, which is where what the person remembers is not the default.
    let say = false;
    if (field.explicit) {
      if (Array.isArray(full)) say = full.includes(key);
      else say = full === true || (full !== false && !sameOf(field, full[key], field.initial));
    }
    if (!say && sameValue(values[key], field.initial)) continue;
    const encoded = field.encode(values[key], say);
    out.push(...encoded);
    if (field.filter && encoded.length > 0) filtered = true;
  }
  return { params: out, filtered };
}

/** Whether the values hold a filter. */
export function isFiltered<F extends FieldSet>(fields: F, values: Values<F>): boolean {
  return encodeAll(fields, values).filtered;
}

/** Whether anything of the set is remembered, which is what makes "no filters" something an address has to say. */
export function isRemembered(fields: FieldSet): boolean {
  return Object.values(fields).some((field) => field.filter && field.stored !== null);
}

/**
 * The search part of an address for the values. What `base` has that is not a parameter of the fields stays (a page's other
 * parameters); `marker` adds "no filters" when the values hold none; `full` is a link to copy, which says the view's own state even
 * where it is the default (a list of keys says only those fields so); given the remembered values instead, the address says it where
 * they differ from the default (an address that says nothing of the sort shows the remembered one).
 */
export function buildSearch<F extends FieldSet>(
  base: URLSearchParams,
  fields: F,
  values: Values<F>,
  marker: boolean,
  full: Full<F> = false,
): string {
  const address = new URLSearchParams(base);
  address.delete(NO_FILTERS_PARAM);
  for (const field of Object.values(fields)) for (const name of field.params) address.delete(name);
  const { params, filtered } = encodeAll(fields, values, full);
  for (const [name, value] of params) address.append(name, value);
  if (marker && !filtered) address.set(NO_FILTERS_PARAM, NO_FILTERS_VALUE);
  const text = address.toString();
  return text === "" ? "" : `?${text}`;
}

/** The request parameters of the values (the set's fields only, each by its own `api`). */
export function paramsOf<F extends FieldSet>(fields: F, values: Values<F>, group?: ParamGroup): Params {
  const out: Params = {};
  for (const key of keysOf(fields)) {
    const field = fields[key];
    if (!field.api || (group !== undefined && field.group !== group)) continue;
    for (const [name, value] of Object.entries(field.api(values[key], values))) if (value !== undefined) out[name] = value;
  }
  return out;
}

/** Whether the Filters drawer holds the field's control: what it counts and what its "Clear all" resets. */
export const inDrawer = <T>(field: Field<T>) => field.filter && !field.outsideDrawer;

/** How many of the drawer's filters are in force: those not at their default. */
export function activeFilters<F extends FieldSet>(fields: F, values: Values<F>): number {
  return keysOf(fields).filter((key) => {
    const field = fields[key];
    return inDrawer(field) && !sameOf(field, values[key], field.initial) && (field.inForce?.(values[key], values) ?? true);
  }).length;
}
