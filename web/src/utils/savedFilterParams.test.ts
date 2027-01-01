import { describe, expect, test } from "vitest";
import { filterParams } from "../test/savedFilterFixtures";
import { GRAPH_FIELDS, LINEAGE_FIELDS, LIST_FIELDS, normalizeList, SUGGESTION_FIELDS } from "./filterFields";
import { openedFilterOf, savedStateOf } from "./savedFilterParams";
import type { FieldSet, Values } from "./viewAddress";

const initials = <F extends FieldSet>(fields: F) => Object.fromEntries(Object.entries(fields).map(([key, field]) => [key, field.initial])) as Values<F>;
const search = (params: { name: string; value: string }[]) => new URLSearchParams(params.map(({ name, value }) => [name, value])).toString();

const list = (patch: Partial<Values<typeof LIST_FIELDS>> = {}) =>
  savedStateOf(LIST_FIELDS, { ...initials(LIST_FIELDS), ...patch }, normalizeList("TABLE"));
const suggestions = (patch: Partial<Values<typeof SUGGESTION_FIELDS>> = {}) =>
  savedStateOf(SUGGESTION_FIELDS, { ...initials(SUGGESTION_FIELDS), ...patch });

/** Every narrowing of the suggestions that is not saved, with a value. */
const PINS = {
  table: { id: 1, label: "billing.public.customers" },
  asset: { id: 2, label: "billing.public.customers.email" },
  client: { id: 3, label: "Agent" },
  linkFrom: { id: 4, label: "" },
  linkTo: { id: 5, label: "" },
  linkKind: "DERIVED_FROM" as const,
  linkAction: "ADD" as const,
};
const PINNED = "tableId=1&assetId=2&clientId=7&linkFromId=4&linkToId=5&linkKind=DERIVED_FROM&linkAction=ADD";

describe("what saving keeps", () => {
  test("is what a copied link says: the filters and the view's own state, also at its default", () => {
    expect(search(list({ q: "bill", classification: ["gdpr", "pii"] }).params())).toBe("q=bill&classification=gdpr&classification=pii&sort=path");
    // A view with no filter says so, so that opening it does not show the reader's remembered ones.
    expect(search(list().params())).toBe("sort=path&filters=none");
  });

  test("leaves out the pins and the line of the graph, and says that something is left out", () => {
    const state = suggestions({ ...PINS, kind: "LINK" });
    expect(search(state.params())).toBe("kind=LINK&sort=path");
    expect(state.leftOut).toBe(true);
    expect(search(suggestions(PINS).params())).toBe("sort=path&filters=none");
    expect(suggestions({ kind: "LINK" }).leftOut).toBe(false);
  });

  test("of the graph and of lineage keeps their subject", () => {
    const graph = savedStateOf(GRAPH_FIELDS, { ...initials(GRAPH_FIELDS), focusId: 10, query: "MATCH (t:Table) RETURN t", suggestedLinks: true });
    expect(filterParams(search(graph.params()))).toEqual(
      expect.arrayContaining([
        { name: "focusId", value: "10" },
        { name: "query", value: "MATCH (t:Table) RETURN t" },
        { name: "suggestedLinks", value: "true" },
      ]),
    );
    const lineage = savedStateOf(LINEAGE_FIELDS, { ...initials(LINEAGE_FIELDS), focusId: 10, view: "paths", fromId: 3 });
    expect(search(lineage.params())).toBe("focusId=10&upstream=3&downstream=3&view=paths&fromId=3&colorBy=none&filters=none");
  });
});

describe("opening saved filters", () => {
  test("takes only the parameters of the page's own fields, whatever was stored", () => {
    const stored = filterParams("q=bill&constructor=1&valueOf=2&toString=3&hasOwnProperty=4&page=7&path=%2Fusers&hasWaitingSuggestions=true");
    expect(savedStateOf(GRAPH_FIELDS, initials(GRAPH_FIELDS)).searchOf(stored)).toBe("?q=bill");
    expect(list().searchOf(stored)).toBe("?q=bill&hasWaitingSuggestions=true");
  });

  test("never takes a pin or a line of the graph, so that a shared filter narrows nothing above Decide all", () => {
    expect(suggestions().searchOf(filterParams(`kind=LINK&${PINNED}`))).toBe("?kind=LINK");
  });

  test("with nothing left says that there are no filters, so that the remembered ones do not take their place", () => {
    expect(list().searchOf([])).toBe("?filters=none");
    expect(list().searchOf(filterParams("constructor=1"))).toBe("?filters=none");
    expect(list().searchOf(filterParams("sort=-name"))).toBe("?sort=-name&filters=none");
    expect(suggestions().searchOf(filterParams(PINNED))).toBe("?filters=none");
    // The marker is a word of its own: another value of it is nothing.
    expect(list().searchOf(filterParams("filters=all&q=x"))).toBe("?q=x");
  });
});

describe("whether the screen shows what is saved", () => {
  test("compares decoded values and not the text", () => {
    const state = list({ q: "bill", described: "yes", classification: ["pii"] });
    expect(state.matches(filterParams("classification=pii&described=true&q=%20bill%20&sort=path"))).toBe(true);
    expect(state.matches(filterParams("classification=pii&described=false&q=bill&sort=path"))).toBe(false);
    expect(state.matches(filterParams("classification=pii&q=bill&sort=path"))).toBe(false);
    expect(list({ q: "bill" }).matches(filterParams("q=bill&described=true"))).toBe(false);
  });

  test("does not count a pin or a line of the graph", () => {
    expect(suggestions({ ...PINS, kind: "LINK" }).matches(filterParams("kind=LINK&sort=path"))).toBe(true);
    expect(suggestions({ kind: "LINK" }).matches(filterParams(`kind=LINK&sort=path&${PINNED}`))).toBe(true);
  });

  test("does not call filters modified that were saved before the page had a state a link always says", () => {
    const state = list({ q: "bill", sort: { field: "name", dir: "desc" } });
    expect(state.matches(filterParams("q=bill"))).toBe(true);
    expect(state.matches(filterParams("q=bill&sort=path"))).toBe(false);
  });

  test("does not call the lineage modified for the remembered classification of a record that names none", () => {
    // A page opened with such a record colours by what the person remembers, which is what a link without the key shows.
    const state = savedStateOf(LINEAGE_FIELDS, { ...initials(LINEAGE_FIELDS), colorBy: "classification", colorClassification: "gdpr" });
    expect(state.matches(filterParams("colorBy=classification&upstream=3&downstream=3&filters=none"))).toBe(true);
    expect(state.matches(filterParams("colorBy=classification&colorClassification=pci&filters=none"))).toBe(false);
  });

  test("counts a subject that was not saved: what a link does not say of it is none", () => {
    const graph = savedStateOf(GRAPH_FIELDS, { ...initials(GRAPH_FIELDS), focusId: 10 });
    expect(graph.matches(filterParams("level=TABLE&depth=1&suggestedLinks=false&filters=none"))).toBe(false);
    expect(graph.matches(filterParams("focusId=10&filters=none"))).toBe(true);
  });

  test("calls modified what no longer applies: a database that is gone, and a word that is none", () => {
    // The page has dropped the database.
    expect(list({ q: "bill" }).matches(filterParams("q=bill&databaseId=9"))).toBe(false);
    expect(list({ q: "bill" }).matches(filterParams("q=bill&origin=NOT_ONE"))).toBe(false);
  });
});

describe("which saved filters an entry says are open", () => {
  test("is the number in its state, and nothing else", () => {
    expect(openedFilterOf({ savedFilter: 4 })).toBe(4);
    for (const state of [null, undefined, "4", {}, { savedFilter: "4" }]) expect(openedFilterOf(state)).toBeNull();
  });
});
