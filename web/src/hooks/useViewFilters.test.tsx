import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, renderWithProviders, screen, waitFor } from "../test/render";
import { useLocation, useNavigate, useNavigationType } from "react-router-dom";
import { idField, isKey, listField, numberChoiceField, sortField, textField, viewChoiceField } from "../utils/viewAddress";
import { withoutOrphanSchema } from "../utils/filterFields";
import { useViewFilters } from "./useViewFilters";

const FIELDS = {
  q: textField("q", "filter.q"),
  databaseId: idField("databaseId", "filter.databaseId"),
  schemaId: idField("schemaId", "filter.schemaId"),
  classification: listField("classification", "filter.classification", isKey),
  sort: sortField(["name", "path"] as const, "path"),
  level: viewChoiceField("level", "level", ["A", "B"] as const, "A"),
  depth: numberChoiceField("depth", "depth", [1, 2, 3], 1),
};

const stored = (name: string) => localStorage.getItem(`hypatia.viewSettings.t.${name}`);
const remember = (name: string, value: unknown) => localStorage.setItem(`hypatia.viewSettings.t.${name}`, JSON.stringify(value));

/** A page that has the filters of FIELDS and shows what it has, with buttons for what a person (or a link) does. */
function Harness() {
  const state = useViewFilters("t", FIELDS, withoutOrphanSchema);
  const location = useLocation();
  const navigate = useNavigate();
  const navigation = useNavigationType();
  return (
    <div>
      <output data-testid="navigation">{navigation}</output>
      <output data-testid="applied">{JSON.stringify(state.applied)}</output>
      <output data-testid="search">{location.search}</output>
      <output data-testid="pathname">{location.pathname}</output>
      <output data-testid="state">{JSON.stringify(location.state)}</output>
      <output data-testid="note">{String(state.link.note)}</output>
      <output data-testid="href">{state.link.href}</output>
      <output data-testid="from">{String(state.fromAddress)}</output>
      <output data-testid="count">{state.activeCount}</output>
      <input aria-label="q" value={state.values.q} onChange={(event) => state.set({ q: event.target.value })} />
      <button onClick={() => state.set({ databaseId: 7, schemaId: null })}>database 7</button>
      <button onClick={() => state.set({ sort: { field: "name", dir: "desc" } })}>sort by name</button>
      <button onClick={() => state.set({ databaseId: 9 })}>database 9</button>
      <button onClick={() => navigate("/t?databaseId=5&q=other")}>open another link</button>
      <button onClick={() => state.drop({ databaseId: null, schemaId: null })}>drop the database</button>
      <button onClick={() => state.set({ databaseId: null })}>unset the database</button>
      <button onClick={state.clear}>clear</button>
      <button onClick={() => navigate("/t?databaseId=9")}>open a link</button>
      <button onClick={() => navigate("/t?filters=none")}>open an unfiltered link</button>
      <button onClick={() => navigate(-1)}>back</button>
      <button onClick={() => navigate(1)}>forward</button>
    </div>
  );
}

const applied = () => JSON.parse(screen.getByTestId("applied").textContent ?? "{}") as Record<string, unknown>;
const search = () => screen.getByTestId("search").textContent;

describe("useViewFilters", () => {
  beforeEach(() => localStorage.clear());
  afterEach(() => {
    localStorage.clear();
    vi.useRealTimers();
  });

  test("an address that has filters shows exactly those, ignores what is remembered and does not overwrite it", async () => {
    remember("filter.q", "mine");
    remember("filter.databaseId", 3);
    remember("filter.classification", ["pii"]);
    renderWithProviders(<Harness />, { route: "/t?databaseId=9&sort=-name" });
    expect(applied()).toMatchObject({ q: "", databaseId: 9, classification: [], sort: { field: "name", dir: "desc" } });
    expect(screen.getByTestId("from")).toHaveTextContent("true");
    // Opening a link writes nothing: not at once and not after the address has been made canonical.
    await act(async () => {});
    expect(stored("filter.q")).toBe('"mine"');
    expect(stored("filter.databaseId")).toBe("3");
    expect(stored("filter.classification")).toBe('["pii"]');
    expect(stored("paging")).toBeNull();
    expect(search()).toBe("?databaseId=9&sort=-name");
  });

  test("the person's own change then makes what is on screen what is remembered, all of it", async () => {
    remember("filter.q", "mine");
    remember("filter.databaseId", 3);
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: "/t?databaseId=9&classification=gdpr" });
    await user.click(screen.getByRole("button", { name: "database 7" }));
    expect(applied()).toMatchObject({ q: "", databaseId: 7, classification: ["gdpr"] });
    expect(stored("filter.databaseId")).toBe("7");
    expect(stored("filter.q")).toBe('""');
    expect(stored("filter.classification")).toBe('["gdpr"]');
    expect(screen.getByTestId("from")).toHaveTextContent("false");
    expect(search()).toBe("?databaseId=7&classification=gdpr");
  });

  test("without a filter in the address the page opens with what is remembered, and the address then follows it", async () => {
    remember("filter.q", "mine");
    remember("filter.databaseId", 3);
    remember("paging", { sortField: "name", sortDir: "desc", pageSize: 40 });
    renderWithProviders(<Harness />, { route: "/t?other=kept" });
    expect(applied()).toMatchObject({ q: "mine", databaseId: 3, sort: { field: "name", dir: "desc" } });
    await act(async () => {});
    expect(search()).toBe("?other=kept&q=mine&databaseId=3&sort=-name");
    expect(screen.getByTestId("from")).toHaveTextContent("false");
  });

  test("only what is different from the default is in the address, and the page stays what it was", async () => {
    renderWithProviders(<Harness />, { route: "/t" });
    await act(async () => {});
    expect(search()).toBe("");
    expect(screen.getByTestId("pathname")).toHaveTextContent("/t");
    await userEvent.setup().click(screen.getByRole("button", { name: "sort by name" }));
    expect(search()).toBe("?sort=-name");
    expect(screen.getByTestId("pathname")).toHaveTextContent("/t");
  });

  test("a link that says there are no filters opens unfiltered for somebody who remembers some, and leaves them alone", async () => {
    remember("filter.q", "mine");
    remember("filter.classification", ["pii"]);
    remember("paging", { sortField: "name", sortDir: "desc", pageSize: 40 });
    renderWithProviders(<Harness />, { route: "/t?filters=none" });
    // The sort is the view's own state, not a filter: the link does not say it, so it is what the person remembers.
    expect(applied()).toMatchObject({ q: "", classification: [], sort: { field: "name", dir: "desc" } });
    expect(screen.getByTestId("count")).toHaveTextContent("0");
    await act(async () => {});
    // The marker stays while what is remembered differs, so a reload shows the same.
    expect(search()).toBe("?sort=-name&filters=none");
    expect(stored("filter.q")).toBe('"mine"');
    expect(stored("filter.classification")).toBe('["pii"]');
    expect(JSON.parse(stored("paging") ?? "{}")).toMatchObject({ sortField: "name", sortDir: "desc" });
  });

  test("the marker goes when nothing is remembered, and comes back in the copied link", async () => {
    renderWithProviders(<Harness />, { route: "/t?filters=none" });
    await act(async () => {});
    expect(search()).toBe("");
    // An unfiltered view must be shareable too: the copied address says so.
    expect(screen.getByTestId("href")).toHaveTextContent(`${window.location.origin}/t?sort=path&level=A&depth=1&filters=none`);
  });

  test("the link copied is absolute, of this origin, and has the applied filters only", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    renderWithProviders(<Harness />, { route: "/t?databaseId=9&unknown=x" });
    const input = screen.getByRole("textbox", { name: "q" });
    // A half-typed text is not in it.
    await act(async () => {
      input.focus();
    });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    await user.type(input, "abc");
    expect(screen.getByTestId("href")).toHaveTextContent(`${window.location.origin}/t?databaseId=9&sort=path&level=A&depth=1`);
    expect(screen.getByTestId("href").textContent).not.toContain("abc");
    expect(screen.getByTestId("href").textContent).not.toContain("unknown");
    await act(async () => {
      vi.advanceTimersByTime(400);
    });
    expect(screen.getByTestId("href")).toHaveTextContent(`/t?q=abc&databaseId=9&sort=path&level=A&depth=1`);
    // A parameter that is not the view's stays in the address that is on screen.
    expect(search()).toBe("?unknown=x&q=abc&databaseId=9");
  });

  test("typed text goes into the address after the debounce, by replacing the entry", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    renderWithProviders(<Harness />, { route: "/t" });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    await user.type(screen.getByRole("textbox", { name: "q" }), "ab");
    expect(search()).toBe("");
    expect(applied().q).toBe("");
    await act(async () => {
      vi.advanceTimersByTime(400);
    });
    expect(search()).toBe("?q=ab");
    expect(applied().q).toBe("ab");
    expect(stored("filter.q")).toBe('"ab"');
    // Replaced, not pushed: no entry of the history per keystroke.
    expect(screen.getByTestId("navigation")).toHaveTextContent("REPLACE");
  });

  test("back, forward and a link to another address of the same page show that address's filters", async () => {
    remember("filter.q", "mine");
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: "/t" });
    await act(async () => {});
    expect(applied().q).toBe("mine");
    await user.click(screen.getByRole("button", { name: "open a link" }));
    expect(applied()).toMatchObject({ q: "", databaseId: 9 });
    expect(screen.getByTestId("from")).toHaveTextContent("true");
    // The link did not touch what is remembered.
    expect(stored("filter.q")).toBe('"mine"');
    await user.click(screen.getByRole("button", { name: "back" }));
    expect(applied()).toMatchObject({ q: "mine", databaseId: null });
    expect(screen.getByRole("textbox", { name: "q" })).toHaveValue("mine");
    await user.click(screen.getByRole("button", { name: "forward" }));
    expect(applied()).toMatchObject({ q: "", databaseId: 9 });
    expect(screen.getByRole("textbox", { name: "q" })).toHaveValue("");
  });

  test("a value that is not one is left out, with one note that can be dismissed", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: "/t?databaseId=abc&classification=ok&q=fine&sort=bogus" });
    expect(applied()).toMatchObject({ q: "fine", databaseId: null, classification: ["ok"], sort: { field: "path", dir: "asc" } });
    expect(screen.getByTestId("note")).toHaveTextContent("true");
    await act(async () => {});
    // The address is made canonical: nothing invalid is left in it.
    expect(search()).toBe("?q=fine&classification=ok");
    expect(screen.getByTestId("note")).toHaveTextContent("true");
    await user.click(screen.getByRole("button", { name: "clear" }));
    expect(screen.getByTestId("note")).toHaveTextContent("false");
  });

  test.each([
    ["a number that is not an id", "databaseId=0"],
    ["a number with a sign", "databaseId=-3"],
    ["a number too large for the contract", "databaseId=99999999999"],
    ["an id twice", "databaseId=1&databaseId=2"],
    ["a text that is too long", `q=${"x".repeat(201)}`],
    ["too many values", `classification=${Array.from({ length: 51 }, (_, index) => `k${index}`).join("&classification=")}`],
    ["a value that is too long", `classification=${"k".repeat(64)}`],
    ["a descending sort of a field that does not exist", "sort=-nope"],
    ["two sorts", "sort=name,path"],
  ])("%s is dropped and said", (_, address) => {
    renderWithProviders(<Harness />, { route: `/t?${address}` });
    expect(applied()).toMatchObject({ q: "", databaseId: null, classification: [] });
    expect(screen.getByTestId("note")).toHaveTextContent("true");
  });

  test("a schema without its database is dropped and said, as a database does not need a schema", () => {
    renderWithProviders(<Harness />, { route: "/t?schemaId=5" });
    expect(applied()).toMatchObject({ databaseId: null, schemaId: null });
    expect(screen.getByTestId("note")).toHaveTextContent("true");
  });

  test("parameters of another page, and unknown ones, are not read and are kept in the address", async () => {
    renderWithProviders(<Harness />, { route: "/t?page=3&pageSize=60&foo=bar" });
    expect(applied()).toMatchObject({ q: "", databaseId: null });
    expect(screen.getByTestId("note")).toHaveTextContent("false");
    await act(async () => {});
    expect(search()).toBe("?page=3&pageSize=60&foo=bar");
  });

  test("what an address brought and the catalog no longer has is dropped without touching what is remembered, and says so", async () => {
    remember("filter.databaseId", 3);
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: "/t?databaseId=77" });
    await user.click(screen.getByRole("button", { name: "drop the database" }));
    expect(applied().databaseId).toBeNull();
    expect(stored("filter.databaseId")).toBe("3");
    expect(screen.getByTestId("note")).toHaveTextContent("true");
    // Something the person remembered that is gone is dropped from memory too, as it always was, with no word about a link.
    await user.click(screen.getByRole("button", { name: "open an unfiltered link" }));
    await user.click(screen.getByRole("button", { name: "back" }));
  });

  test("a remembered value that the rules no longer allow is brought in line in storage", async () => {
    remember("filter.schemaId", 5);
    renderWithProviders(<Harness />, { route: "/t" });
    await act(async () => {});
    expect(applied().schemaId).toBeNull();
    expect(stored("filter.schemaId")).toBe("null");
    expect(screen.getByTestId("note")).toHaveTextContent("false");
  });

  test("clear puts every filter back to its default and leaves the sort order", async () => {
    remember("filter.q", "mine");
    remember("filter.databaseId", 3);
    remember("paging", { sortField: "name", sortDir: "desc", pageSize: 40 });
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: "/t" });
    await act(async () => {});
    await user.click(screen.getByRole("button", { name: "clear" }));
    expect(applied()).toMatchObject({ q: "", databaseId: null, sort: { field: "name", dir: "desc" } });
    expect(search()).toBe("?sort=-name");
    expect(stored("filter.databaseId")).toBe("null");
  });

  test("the sort order of an address is not remembered until the person changes it, and then it is, with the page size kept", async () => {
    remember("paging", { sortField: "path", sortDir: "asc", pageSize: 40 });
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: "/t?sort=-path" });
    await act(async () => {});
    expect(JSON.parse(stored("paging") ?? "{}")).toEqual({ sortField: "path", sortDir: "asc", pageSize: 40 });
    await user.click(screen.getByRole("button", { name: "sort by name" }));
    expect(JSON.parse(stored("paging") ?? "{}")).toEqual({ sortField: "name", sortDir: "desc", pageSize: 40 });
  });

  describe("the view's own state", () => {
    test("an address with filters and without a sort, level or depth shows the remembered ones, and writes nothing", async () => {
      remember("paging", { sortField: "name", sortDir: "desc", pageSize: 40 });
      remember("level", "B");
      remember("depth", 3);
      renderWithProviders(<Harness />, { route: "/t?databaseId=9" });
      expect(applied()).toMatchObject({ databaseId: 9, sort: { field: "name", dir: "desc" }, level: "B", depth: 3 });
      await act(async () => {});
      // The address follows what is on screen, and what is remembered is as it was.
      expect(search()).toBe("?databaseId=9&sort=-name&level=B&depth=3");
      expect(JSON.parse(stored("paging") ?? "{}")).toEqual({ sortField: "name", sortDir: "desc", pageSize: 40 });
      expect(stored("level")).toBe('"B"');
      expect(stored("depth")).toBe("3");
    });

    test("what an address says of them wins, and the first change of a filter remembers what is on screen", async () => {
      remember("level", "B");
      remember("depth", 3);
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/t?databaseId=9&level=A" });
      expect(applied()).toMatchObject({ level: "A", depth: 3 });
      await user.click(screen.getByRole("button", { name: "database 7" }));
      expect(stored("level")).toBe('"A"');
      expect(stored("depth")).toBe("3");
    });

    test("the copied link of a view says its sort, level and depth even where they are the default; the live address does not", async () => {
      renderWithProviders(<Harness />, { route: "/t?databaseId=9" });
      await act(async () => {});
      expect(search()).toBe("?databaseId=9");
      expect(screen.getByTestId("href")).toHaveTextContent(`/t?databaseId=9&sort=path&level=A&depth=1`);
    });
  });

  describe("a change of only the view's own state or of nothing", () => {
    test("a sort click on an opened link leaves what is remembered and the note alone", async () => {
      remember("filter.q", "mine");
      remember("filter.databaseId", 3);
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/t?databaseId=abc&classification=gdpr" });
      expect(screen.getByTestId("note")).toHaveTextContent("true");
      await user.click(screen.getByRole("button", { name: "sort by name" }));
      expect(screen.getByTestId("from")).toHaveTextContent("true");
      expect(screen.getByTestId("note")).toHaveTextContent("true");
      expect(stored("filter.q")).toBe('"mine"');
      expect(stored("filter.databaseId")).toBe("3");
      expect(stored("filter.classification")).toBeNull();
      expect(JSON.parse(stored("paging") ?? "{}")).toMatchObject({ sortField: "name", sortDir: "desc" });
      expect(applied()).toMatchObject({ classification: ["gdpr"], sort: { field: "name", dir: "desc" } });
    });

    test("a filter set to the value it has is no change of a filter", async () => {
      remember("filter.q", "mine");
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/t?databaseId=9" });
      await user.click(screen.getByRole("button", { name: "database 9" }));
      expect(screen.getByTestId("from")).toHaveTextContent("true");
      expect(stored("filter.q")).toBe('"mine"');
      expect(stored("filter.databaseId")).toBeNull();
    });

    test("another value of a filter is one, and then it takes over", async () => {
      remember("filter.q", "mine");
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/t?databaseId=9" });
      await user.click(screen.getByRole("button", { name: "database 7" }));
      expect(screen.getByTestId("from")).toHaveTextContent("false");
      expect(stored("filter.databaseId")).toBe("7");
      expect(stored("filter.q")).toBe('""');
    });
  });

  describe("what is written when nobody came from an address", () => {
    test("a change writes what was changed, so what another tab remembered meanwhile is kept", async () => {
      remember("filter.q", "mine");
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/t" });
      await act(async () => {});
      // Another tab changes the database after this one has been opened.
      remember("filter.databaseId", 3);
      await user.click(screen.getByRole("button", { name: "sort by name" }));
      expect(stored("filter.databaseId")).toBe("3");
      expect(stored("filter.q")).toBe('"mine"');
      expect(JSON.parse(stored("paging") ?? "{}")).toMatchObject({ sortField: "name", sortDir: "desc" });
    });

    test("what a rule of the view changed along with it is written too", async () => {
      remember("filter.databaseId", 3);
      remember("filter.schemaId", 5);
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/t" });
      await act(async () => {});
      expect(applied()).toMatchObject({ databaseId: 3, schemaId: 5 });
      // Only the database is changed: a schema belongs to one database, and the rule of the view clears it along with it.
      await user.click(screen.getByRole("button", { name: "unset the database" }));
      expect(stored("filter.databaseId")).toBe("null");
      expect(stored("filter.schemaId")).toBe("null");
    });
  });

  describe("text typed when another address is opened", () => {
    test("is the address's text, and the debounce does not commit what was typed", async () => {
      vi.useFakeTimers({ shouldAdvanceTime: true });
      remember("filter.q", "mine");
      const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
      renderWithProviders(<Harness />, { route: "/t?databaseId=1" });
      await user.type(screen.getByRole("textbox", { name: "q" }), "abc");
      // Within the 300 ms the person follows a link to another address of the page.
      await user.click(screen.getByRole("button", { name: "open a link" }));
      await act(async () => {
        vi.advanceTimersByTime(1000);
      });
      expect(applied()).toMatchObject({ q: "", databaseId: 9 });
      expect(screen.getByRole("textbox", { name: "q" })).toHaveValue("");
      expect(search()).toBe("?databaseId=9");
      expect(stored("filter.q")).toBe('"mine"');
    });

    test("is dropped for a link that has the same text the page had", async () => {
      vi.useFakeTimers({ shouldAdvanceTime: true });
      const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
      renderWithProviders(<Harness />, { route: "/t?databaseId=1" });
      await user.type(screen.getByRole("textbox", { name: "q" }), "abc");
      await user.click(screen.getByRole("button", { name: "open an unfiltered link" }));
      await act(async () => {
        vi.advanceTimersByTime(1000);
      });
      expect(applied().q).toBe("");
      expect(screen.getByRole("textbox", { name: "q" })).toHaveValue("");
      expect(stored("filter.q")).toBeNull();
    });
  });

  test("what the entry says is open stays through the hook's own replaces, and a link or another entry starts without it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness />, { route: { pathname: "/t", search: "?databaseId=9&q=a", state: { savedFilter: 3 } } });
    const entry = () => screen.getByTestId("state").textContent;
    // A choice, the typed text after its debounce, and a value nobody asked to drop: each replaces the entry and keeps its state.
    await user.click(screen.getByRole("button", { name: "database 7" }));
    expect(search()).toContain("databaseId=7");
    await user.type(screen.getByRole("textbox", { name: "q" }), "b");
    await waitFor(() => expect(search()).toContain("q=ab"));
    expect(entry()).toBe('{"savedFilter":3}');
    await user.click(screen.getByRole("button", { name: "drop the database" }));
    expect(search()).not.toContain("databaseId");
    expect(entry()).toBe('{"savedFilter":3}');

    await user.click(screen.getByRole("button", { name: "open a link" }));
    expect(entry()).toBe("null");
    await user.click(screen.getByRole("button", { name: "back" }));
    expect(entry()).toBe('{"savedFilter":3}');
    await user.click(screen.getByRole("button", { name: "forward" }));
    expect(entry()).toBe("null");
  });
});
