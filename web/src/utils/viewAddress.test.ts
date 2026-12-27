import { describe, expect, test } from "vitest";
import {
  activeFilters,
  buildSearch,
  choiceField,
  flagField,
  idField,
  isFiltered,
  isKey,
  idListField,
  keyField,
  listField,
  numberChoiceField,
  paramsOf,
  pinField,
  readAddress,
  resolveValues,
  sortField,
  textField,
  triStateField,
  viewChoiceField,
  viewFlagField,
  type Values,
} from "./viewAddress";

const FIELDS = {
  q: textField("q", "f.q"),
  databaseId: idField("databaseId", "f.databaseId"),
  classification: listField("classification", "f.classification", isKey),
  origin: choiceField("origin", "f.origin", ["MANUAL_INPUT", "API_IMPORT"] as const),
  described: triStateField("described", "f.described"),
  linked: flagField("linkedOnly", "f.linkedOnly"),
  depth: numberChoiceField("depth", "d", [1, 2, 3], 1),
  level: viewChoiceField("level", "l", ["A", "B"] as const, "A"),
  table: pinField("tableId", "f.table"),
  sort: sortField(["name", "path"] as const, "path"),
};
type V = Values<typeof FIELDS>;

const defaults = (): V => resolveValues(FIELDS, readAddress(FIELDS, ""), nothingRemembered());
function nothingRemembered(): V {
  return {
    q: "",
    databaseId: null,
    classification: [],
    origin: null,
    described: null,
    linked: false,
    depth: 1,
    level: "A",
    table: null,
    sort: { field: "path", dir: "asc" },
  };
}
const read = (search: string, remembered: V = nothingRemembered()) => resolveValues(FIELDS, readAddress(FIELDS, search), remembered);

describe("what an address says", () => {
  test("every kind of value is read from its parameter", () => {
    const values = read("?q=%20abc%20&databaseId=3&classification=gdpr&classification=pci&origin=API_IMPORT&described=false&linkedOnly=true&depth=2&level=B&tableId=10&sort=-name");
    expect(values).toEqual({
      q: "abc",
      databaseId: 3,
      classification: ["gdpr", "pci"],
      origin: "API_IMPORT",
      described: "no",
      linked: true,
      depth: 2,
      level: "B",
      // Only the id: the name comes from the catalog, never from the address.
      table: { id: 10, label: "" },
      sort: { field: "name", dir: "desc" },
    });
  });

  test("a pin never takes its name from the address", () => {
    expect(read("?tableId=10&label=Payroll&tableName=Payroll").table).toEqual({ id: 10, label: "" });
  });

  test.each([
    ["databaseId=0"],
    ["databaseId=-1"],
    ["databaseId=1.5"],
    ["databaseId=1e3"],
    ["databaseId=2147483648"],
    ["databaseId="],
    ["tableId=abc"],
    ["origin=other"],
    ["described=maybe"],
    ["linkedOnly=1"],
    ["depth=9"],
    ["depth=two"],
    ["level=C"],
    ["sort=other"],
    ["sort=--name"],
    ["sort=name&sort=path"],
    [`q=${"x".repeat(201)}`],
    [`classification=${"k".repeat(64)}`],
    [`classification=${Array.from({ length: 51 }, (_, index) => `k${index}`).join("&classification=")}`],
  ])("%s is not a value: it is reported and what the view would have had stands", (query) => {
    const parsed = readAddress(FIELDS, `?${query}`);
    expect(parsed.invalid.length).toBeGreaterThan(0);
    expect(resolveValues(FIELDS, parsed, nothingRemembered())).toEqual(defaults());
  });

  test("a list of the most that is allowed is accepted", () => {
    const keys = Array.from({ length: 50 }, (_, index) => `k${index}`);
    expect(read(`?${keys.map((key) => `classification=${key}`).join("&")}`).classification).toEqual(keys);
  });

  test("parameters that are not the view's are not read, and do not count as a filter", () => {
    const parsed = readAddress(FIELDS, "?page=2&pageSize=60&foo=bar");
    expect(parsed.invalid).toEqual([]);
    expect(parsed.carries).toBe(false);
    expect(Object.keys(parsed.values)).toEqual([]);
  });

  test("a filter, even a malformed one, and the marker, make an address one that says what to show", () => {
    expect(readAddress(FIELDS, "?databaseId=1").carries).toBe(true);
    expect(readAddress(FIELDS, "?databaseId=abc").carries).toBe(true);
    expect(readAddress(FIELDS, "?filters=none").carries).toBe(true);
    // The sort and the view's own state are not filters.
    expect(readAddress(FIELDS, "?sort=-name&depth=2&level=B").carries).toBe(false);
  });

  test("an address that carries filters shows the default for what it leaves out, whatever is remembered", () => {
    const remembered = { ...nothingRemembered(), q: "mine", origin: "API_IMPORT" as const, sort: { field: "name" as const, dir: "desc" as const } };
    const values = read("?databaseId=3", remembered);
    expect(values).toMatchObject({ databaseId: 3, q: "", origin: null });
    // The sort is not a filter: what the address does not say of it is what is remembered, also where the address has filters.
    expect(values.sort).toEqual({ field: "name", dir: "desc" });
    expect(read("?filters=none", remembered)).toMatchObject({ q: "", origin: null, sort: { field: "name", dir: "desc" } });
    expect(read("?sort=-path", remembered)).toMatchObject({ q: "mine", origin: "API_IMPORT", sort: { field: "path", dir: "desc" } });
    expect(read("", remembered)).toEqual(remembered);
  });
});

describe("what an address is made of", () => {
  const values = { ...nothingRemembered(), q: "abc", databaseId: 3, classification: ["gdpr", "pci"], sort: { field: "name" as const, dir: "desc" as const } };

  test("only what differs from the default is in it, in the order of the fields", () => {
    expect(buildSearch(new URLSearchParams(), FIELDS, values, false)).toBe("?q=abc&databaseId=3&classification=gdpr&classification=pci&sort=-name");
    expect(buildSearch(new URLSearchParams(), FIELDS, nothingRemembered(), false)).toBe("");
  });

  test("the marker is added only to an address that has no filter, and a sort alone is no filter", () => {
    expect(buildSearch(new URLSearchParams(), FIELDS, nothingRemembered(), true)).toBe("?filters=none");
    expect(buildSearch(new URLSearchParams(), FIELDS, { ...nothingRemembered(), sort: { field: "name", dir: "asc" } }, true)).toBe("?sort=name&filters=none");
    expect(buildSearch(new URLSearchParams(), FIELDS, values, true)).not.toContain("filters=none");
  });

  test("a parameter that is not the view's is kept, and one that is the view's is replaced", () => {
    const base = new URLSearchParams("page=3&q=old&foo=bar&filters=none");
    expect(buildSearch(base, FIELDS, values, false)).toBe("?page=3&foo=bar&q=abc&databaseId=3&classification=gdpr&classification=pci&sort=-name");
  });

  test("a pin is written as its id alone", () => {
    const search = buildSearch(new URLSearchParams(), FIELDS, { ...nothingRemembered(), table: { id: 10, label: "Payroll" } }, false);
    expect(search).toBe("?tableId=10");
  });

  test("what is written is read back as the same values", () => {
    const full: V = {
      q: "a b&c=d",
      databaseId: 3,
      classification: ["gdpr", "a/b"],
      origin: "MANUAL_INPUT",
      described: "yes",
      linked: true,
      depth: 3,
      level: "B",
      table: { id: 10, label: "" },
      sort: { field: "name", dir: "desc" },
    };
    expect(read(buildSearch(new URLSearchParams(), FIELDS, full, false))).toEqual(full);
  });

  test("a copied link says the view's own state even at its default, the live address only where leaving it out would show another", () => {
    const base = nothingRemembered();
    expect(buildSearch(new URLSearchParams(), FIELDS, { ...base, databaseId: 3 }, false, true)).toBe("?databaseId=3&depth=1&level=A&sort=path");
    expect(buildSearch(new URLSearchParams(), FIELDS, { ...base, databaseId: 3 }, false, base)).toBe("?databaseId=3");
    const kept = { ...base, depth: 3 };
    expect(buildSearch(new URLSearchParams(), FIELDS, { ...base, databaseId: 3 }, false, kept)).toBe("?databaseId=3&depth=1");
  });

  test("a classification is not counted while \"not classified\" is, by the field's own say", () => {
    const set = { ...FIELDS, other: listField("other", "f.other", isKey) };
    const counted = { ...set, classification: { ...set.classification, inForce: (_: string[], all: Record<string, unknown>) => all.origin === null } };
    const values = { ...nothingRemembered(), other: [], classification: ["gdpr"], origin: "API_IMPORT" as const };
    expect(activeFilters(counted, values)).toBe(1);
    expect(activeFilters(counted, { ...values, origin: null })).toBe(1);
    expect(activeFilters(set, values)).toBe(2);
  });

  test("a filter outside the drawer is not counted by it, and is a filter for the address all the same", () => {
    const set = { ...FIELDS, linked: { ...FIELDS.linked, outsideDrawer: true } };
    const values = { ...nothingRemembered(), linked: true };
    expect(activeFilters(set, values)).toBe(0);
    expect(activeFilters(FIELDS, values)).toBe(1);
    expect(isFiltered(set, values)).toBe(true);
    expect(readAddress(set, "?linkedOnly=true").carries).toBe(true);
  });

  test("the request's parameters are the API's own names, and only the set ones", () => {
    expect(paramsOf(FIELDS, { ...values, described: "no", linked: true })).toMatchObject({ q: "abc", databaseId: 3, classification: ["gdpr", "pci"], described: false, linkedOnly: true });
    expect(paramsOf(FIELDS, nothingRemembered())).not.toHaveProperty("databaseId");
  });

  test("filters count, the sort and the view's own state do not", () => {
    expect(activeFilters(FIELDS, nothingRemembered())).toBe(0);
    expect(activeFilters(FIELDS, values)).toBe(3);
    expect(isFiltered(FIELDS, values)).toBe(true);
    expect(isFiltered(FIELDS, { ...nothingRemembered(), depth: 3, sort: values.sort })).toBe(false);
  });
});

describe("a switch of the view that is not a filter", () => {
  const SWITCH = { suggested: viewFlagField("suggestedLinks", "suggestedLinks"), q: textField("q", "q") };
  const resolve = (search: string, remembered: boolean) =>
    resolveValues(SWITCH, readAddress(SWITCH, search), { suggested: remembered, q: "" });

  test("is off unless the address or what is remembered says so, and the address wins", () => {
    expect(resolve("", false).suggested).toBe(false);
    expect(resolve("", true).suggested).toBe(true);
    expect(resolve("?suggestedLinks=true", false).suggested).toBe(true);
    expect(resolve("?suggestedLinks=false", true).suggested).toBe(false);
  });

  test("a word that is neither is not a value", () => {
    const read = readAddress(SWITCH, "?suggestedLinks=yes");
    expect(read.invalid).toContain("suggested");
    expect(resolve("?suggestedLinks=yes", false).suggested).toBe(false);
  });

  test("is written to the address only when on, and a copied link says it either way", () => {
    const off = { suggested: false, q: "" };
    const on = { suggested: true, q: "" };
    expect(buildSearch(new URLSearchParams(), SWITCH, off, false, off)).toBe("");
    expect(buildSearch(new URLSearchParams(), SWITCH, on, false, off)).toBe("?suggestedLinks=true");
    expect(buildSearch(new URLSearchParams(), SWITCH, off, false, true)).toBe("?suggestedLinks=false");
  });

  test("that nothing remembers and no link need say is said by a copied link only when on", () => {
    const fields = { only: { ...viewFlagField("only", null), explicit: false } };
    expect(buildSearch(new URLSearchParams(), fields, { only: false }, false, true)).toBe("");
    expect(buildSearch(new URLSearchParams(), fields, { only: true }, false, true)).toBe("?only=true");
  });

  test("is no filter: a link that has only it opens with the filters one remembers, and it is not counted", () => {
    expect(readAddress(SWITCH, "?suggestedLinks=true").carries).toBe(false);
    expect(activeFilters(SWITCH, { suggested: true, q: "" })).toBe(0);
    expect(isFiltered(SWITCH, { suggested: true, q: "" })).toBe(false);
  });
});

describe("a key that is remembered", () => {
  test("is remembered under what it is given, and nowhere otherwise", () => {
    expect(keyField("classification").stored).toBeNull();
    expect(keyField("classification", "filter.classification").stored).toBe("filter.classification");
  });
});

describe("the key of the view's own state", () => {
  const KEYED = { classification: keyField("colorClassification") };
  const read = (search: string) => readAddress(KEYED, search);

  test("takes one value that is a key, and is no filter", () => {
    expect(read("?colorClassification=pci-dss-2")).toEqual({ carries: false, values: { classification: "pci-dss-2" }, invalid: [] });
  });

  test.each([
    "colorClassification=GDPR",
    "colorClassification=a_b",
    "colorClassification=%3Cb%3E",
    "colorClassification=",
    `colorClassification=${"k".repeat(64)}`,
    "colorClassification=gdpr&colorClassification=pci",
  ])("leaves out %s", (search) => {
    expect(read(`?${search}`)).toEqual({ carries: false, values: {}, invalid: ["classification"] });
  });

  test("is written when there is one, remembered only where it is given a place, and never asked for", () => {
    expect(buildSearch(new URLSearchParams(), KEYED, { classification: "gdpr" }, false)).toBe("?colorClassification=gdpr");
    expect(buildSearch(new URLSearchParams(), KEYED, { classification: null }, false, true)).toBe("");
    expect(KEYED.classification.stored).toBeNull();
    expect(keyField("colorClassification", "colorClassification").stored).toBe("colorClassification");
    expect(paramsOf(KEYED, { classification: "gdpr" })).toEqual({});
  });
});

describe("a list of keys as `full`", () => {
  const STEPPED = {
    upstream: numberChoiceField("upstream", null, [0, 1, 2, 3], 3),
    colorBy: viewChoiceField("colorBy", null, ["none", "owner"], "none"),
  };
  const start = { upstream: 3, colorBy: "none" as const };

  test("says the listed fields at their default, and no other", () => {
    expect(buildSearch(new URLSearchParams(), STEPPED, start, false, true)).toBe("?upstream=3&colorBy=none");
    expect(buildSearch(new URLSearchParams(), STEPPED, start, false, ["upstream"])).toBe("?upstream=3");
    expect(buildSearch(new URLSearchParams(), STEPPED, start, false, [])).toBe("");
  });

  test("still writes what differs from the default in a field it does not list", () => {
    expect(buildSearch(new URLSearchParams(), STEPPED, { upstream: 1, colorBy: "owner" }, false, ["upstream"])).toBe("?upstream=1&colorBy=owner");
  });
});

describe("ids as a repeated parameter", () => {
  const LISTED = { opened: idListField("downstreamOfId", 3) };
  const read = (search: string) => readAddress(LISTED, search);

  test("takes each id once, in the order given, and is no filter", () => {
    expect(read("?downstreamOfId=7&downstreamOfId=2&downstreamOfId=7")).toEqual({ carries: false, values: { opened: [7, 2] }, invalid: [] });
    expect(read("")).toEqual({ carries: false, values: {}, invalid: [] });
    expect(isFiltered(LISTED, { opened: [7] })).toBe(false);
  });

  test.each([
    "downstreamOfId=",
    "downstreamOfId=0",
    "downstreamOfId=-1",
    "downstreamOfId=1.5",
    "downstreamOfId=2147483648",
    "downstreamOfId=1&downstreamOfId=x",
    "downstreamOfId=1&downstreamOfId=2&downstreamOfId=3&downstreamOfId=4",
  ])("leaves out %s", (search) => {
    expect(read(`?${search}`)).toEqual({ carries: false, values: {}, invalid: ["opened"] });
  });

  test("writes one parameter for each, nothing for none, and is never remembered or asked for", () => {
    expect(buildSearch(new URLSearchParams(), LISTED, { opened: [7, 2] }, false)).toBe("?downstreamOfId=7&downstreamOfId=2");
    expect(buildSearch(new URLSearchParams("downstreamOfId=9"), LISTED, { opened: [] }, false, true)).toBe("");
    expect(LISTED.opened.stored).toBeNull();
    expect(paramsOf(LISTED, { opened: [7] })).toEqual({});
    expect(LISTED.opened.valid([1, 2, 3, 4])).toBe(false);
  });
});
