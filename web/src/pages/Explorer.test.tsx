import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import Explorer from "./Explorer";
import { asset, column, page } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { stubVirtualLayout } from "../test/virtualLayout";
import { act } from "@testing-library/react";

const database = asset({ id: 100, kind: "DATABASE", name: "billing", path: "billing", schemaId: null, schemaName: null, parentId: null, childCount: 1, tableType: null, rowEstimate: null });
const schema = asset({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public", parentId: 100, childCount: 150, tableType: null, rowEstimate: null });
const tables = (from: number, count: number) =>
  Array.from({ length: count }, (_, index) =>
    asset({ id: 1000 + from + index, name: `t${String(from + index).padStart(3, "0")}`, childCount: 0, classifications: index === 0 ? [classificationRef()] : [] }),
  );

function PathProbe() {
  return <div data-testid="path">{useLocation().pathname}</div>;
}

function setup(failTables = false) {
  const fetchMock = mockFetch([
    {
      match: "/api/v1/assets",
      respond: (url) => {
        const params = new URL(url, "http://x").searchParams;
        const parent = params.get("parentId");
        if (params.get("q")) {
          const kind = params.get("kind");
          if (params.get("q") === "zzz") return jsonResponse(200, page([]));
          return jsonResponse(200, page(kind === "COLUMN" ? [column({ id: 77, name: "email" })] : [], kind === "COLUMN" ? 1 : 0));
        }
        if (parent === null) return jsonResponse(200, page([database]));
        if (parent === "100") return jsonResponse(200, page([schema]));
        if (parent === "5") {
          if (failTables) return jsonResponse(500, { title: "boom" });
          const pageNumber = Number(params.get("page"));
          return jsonResponse(200, page(pageNumber === 1 ? tables(0, 100) : tables(100, 50), 150));
        }
        return jsonResponse(200, page([]));
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
const assetCalls = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x")).filter((url) => url.pathname === "/api/v1/assets");

function renderExplorer() {
  return renderWithProviders(
    <Routes>
      <Route path="/explorer" element={<Explorer />} />
      <Route path="*" element={<PathProbe />} />
    </Routes>,
    { route: "/explorer" },
  );
}

describe("Explorer page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  test("loads only the databases until a node is opened, as a tree", async () => {
    const fetchMock = setup();
    renderExplorer();
    const item = await screen.findByRole("treeitem", { name: /billing/ });
    expect(screen.getByRole("tree", { name: "Explorer" })).toBeInTheDocument();
    expect(item).toHaveAttribute("aria-level", "1");
    expect(item).toHaveAttribute("aria-expanded", "false");
    expect(assetCalls(fetchMock).map((url) => url.searchParams.get("parentId"))).toEqual([null]);
    expect(screen.getByText("1 schema")).toBeInTheDocument();
  });

  test("a classification found on the columns is no tab stop of the tree, and why it is outlined is text for a screen reader", async () => {
    const found = classificationRef({ id: 3, key: "pci", name: "PCI DSS", color: "red" });
    vi.stubGlobal(
      "fetch",
      mockFetch([{ match: "/api/v1/assets", respond: () => jsonResponse(200, page([{ ...database, columnClassifications: [found] }])) }]),
    );
    renderExplorer();
    const item = await screen.findByRole("treeitem", { name: /billing/ });
    expect(within(item).getByText("PCI DSS").closest(".mantine-Badge-root")).not.toHaveAttribute("tabindex");
    expect(within(item).getByText("(Found on its columns)")).toBeInTheDocument();
    // Read out as the name of the row, the hint is set apart from the label and from what follows it.
    expect(item).toHaveAccessibleName(expect.stringMatching(/PCI DSS \(Found on its columns\)/));
    expect(screen.getByRole("tree").querySelectorAll('[tabindex="0"]')).toHaveLength(1);
  });

  test("arrow keys open and close levels, move between rows and Enter opens the asset", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderExplorer();
    const item = await screen.findByRole("treeitem", { name: /billing/ });
    item.focus();
    await user.keyboard("{ArrowRight}");
    const child = await screen.findByRole("treeitem", { name: /public/ });
    expect(child).toHaveAttribute("aria-level", "2");
    const request = assetCalls(fetchMock).find((url) => url.searchParams.get("parentId") === "100");
    expect(request?.searchParams.get("kind")).toBe("SCHEMA");
    expect(screen.getByRole("treeitem", { name: /billing/ })).toHaveAttribute("aria-expanded", "true");

    await user.keyboard("{ArrowDown}");
    expect(child).toHaveFocus();
    await user.keyboard("{ArrowLeft}");
    expect(screen.getByRole("treeitem", { name: /billing/ })).toHaveFocus();
    await user.keyboard("{ArrowLeft}");
    await waitFor(() => expect(screen.queryByRole("treeitem", { name: /public/ })).not.toBeInTheDocument());

    await user.keyboard("{Enter}");
    expect(screen.getByTestId("path")).toHaveTextContent("/assets/100");
  });

  test("a long level ends in a Show more row that loads the next page", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderExplorer();
    const db = await screen.findByRole("treeitem", { name: /billing/ });
    db.focus();
    await user.keyboard("{ArrowRight}");
    const schemaItem = await screen.findByRole("treeitem", { name: /public/ });
    schemaItem.focus();
    await user.keyboard("{ArrowRight}");
    await screen.findByText("t000");
    expect(screen.queryByText("t100")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Show 50 more" }));
    await screen.findByText("t149");
    const pages = assetCalls(fetchMock)
      .filter((url) => url.searchParams.get("parentId") === "5")
      .map((url) => `${url.searchParams.get("kind")}:${url.searchParams.get("page")}:${url.searchParams.get("pageSize")}`);
    expect(pages).toEqual(["TABLE:1:100", "TABLE:2:100"]);
    expect(screen.queryByRole("button", { name: /Show .* more/ })).not.toBeInTheDocument();
  });

  test("the opened levels are remembered", async () => {
    const user = userEvent.setup();
    setup();
    const first = renderExplorer();
    (await screen.findByRole("treeitem", { name: /billing/ })).focus();
    await user.keyboard("{ArrowRight}");
    await screen.findByRole("treeitem", { name: /public/ });
    first.unmount();

    renderExplorer();
    expect(await screen.findByRole("treeitem", { name: /public/ })).toBeInTheDocument();
  });

  test("ArrowUp and End move over the rows, ArrowRight on an open node steps into it, and Enter on Show more loads", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderExplorer();
    (await screen.findByRole("treeitem", { name: /billing/ })).focus();
    await user.keyboard("{ArrowRight}");
    await screen.findByRole("treeitem", { name: /public/ });
    await user.keyboard("{ArrowRight}");
    expect(screen.getByRole("treeitem", { name: /public/ })).toHaveFocus();
    await user.keyboard("{ArrowRight}");
    await screen.findByText("t000");
    await user.keyboard("{ArrowRight}");
    expect(screen.getByText("t000").closest("[role=treeitem]")).toHaveFocus();
    await user.keyboard("{ArrowUp}");
    expect(screen.getByRole("treeitem", { name: /public/ })).toHaveFocus();
    await user.keyboard("{End}");
    expect(screen.getByRole("treeitem", { name: /Show 50 more/ })).toHaveFocus();
    await user.keyboard("{Enter}");
    await screen.findByText("t149");
    expect(assetCalls(fetchMock).filter((url) => url.searchParams.get("page") === "2")).toHaveLength(1);
  });

  test("a level that fails to load says so inside the tree", async () => {
    const user = userEvent.setup();
    setup(true);
    renderExplorer();
    (await screen.findByRole("treeitem", { name: /billing/ })).focus();
    await user.keyboard("{ArrowRight}");
    (await screen.findByRole("treeitem", { name: /public/ })).focus();
    await user.keyboard("{ArrowRight}");
    expect(await screen.findByText("This level could not be loaded.")).toBeInTheDocument();
  });

  test("no tree is announced before there is a row in it, nor when the first level fails", async () => {
    let answer: (response: Response) => void = () => {};
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/assets", respond: () => new Promise<Response>((resolve) => { answer = resolve; }) }]));
    renderExplorer();
    expect(await screen.findByRole("heading", { name: "Explorer" })).toBeInTheDocument();
    expect(screen.queryByRole("tree")).not.toBeInTheDocument();
    await act(async () => answer(jsonResponse(400, { title: "boom" })));
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(screen.queryByRole("tree")).not.toBeInTheDocument();
  });

  test("searching lists the matches across the catalog with their place instead of the tree", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderExplorer();
    await screen.findByRole("treeitem", { name: /billing/ });
    await user.type(screen.getByRole("textbox", { name: "Search the catalog" }), "ema");
    expect(await screen.findByRole("list", { name: "Matches" }, { timeout: 2000 })).toBeInTheDocument();
    expect(screen.getByText("billing / public / invoices")).toBeInTheDocument();
    expect(screen.queryByRole("tree")).not.toBeInTheDocument();
    const kinds = assetCalls(fetchMock)
      .filter((url) => url.searchParams.get("q") === "ema")
      .map((url) => url.searchParams.get("kind"));
    expect(kinds.sort()).toEqual(["COLUMN", "DATABASE", "SCHEMA", "TABLE"]);
  });

  test("a search with no match says so", async () => {
    const user = userEvent.setup();
    setup();
    renderExplorer();
    await screen.findByRole("treeitem", { name: /billing/ });
    await user.type(screen.getByRole("textbox", { name: "Search the catalog" }), "zzz");
    expect(await screen.findByText("Nothing has that name.", {}, { timeout: 2000 })).toBeInTheDocument();
  });

  test("the note on a long list of matches counts with the language's grouping", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/assets",
          respond: (url) => {
            const params = new URL(url, "http://x").searchParams;
            if (params.get("q")) return jsonResponse(200, page(params.get("kind") === "COLUMN" ? [column({ id: 77, name: "email" })] : [], params.get("kind") === "COLUMN" ? 12345 : 0));
            return jsonResponse(200, page([database]));
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderExplorer();
    await screen.findByRole("treeitem", { name: /billing/ });
    expect(screen.getByRole("textbox", { name: "Search the catalog" })).toHaveAttribute("maxlength", "200");
    await user.type(screen.getByRole("textbox", { name: "Search the catalog" }), "mail");
    expect(await screen.findByText("Showing 1 of 12,345 matches. Narrow the search to see the rest.", {}, { timeout: 2000 })).toBeInTheDocument();
  });

  describe("a level long enough to be windowed", () => {
    const BIG_SCHEMA = { ...schema, childCount: 450 };
    const mountedItems = () => screen.queryAllByRole("treeitem");

    const originalScrollTo = window.scrollTo;
    const originalScrollY = Object.getOwnPropertyDescriptor(window, "scrollY");
    afterEach(() => {
      // An own property shadows the prototype's getter; removing it restores the default.
      delete (document.documentElement as { scrollHeight?: number }).scrollHeight;
      if (originalScrollY) Object.defineProperty(window, "scrollY", originalScrollY);
      else delete (window as { scrollY?: number }).scrollY;
      window.scrollTo = originalScrollTo;
    });

    // happy-dom lays nothing out and does not scroll: window.scrollTo moves scrollY and tells the virtualizer, the
    // document is tall enough to scroll in, and the list's top moves up by what was scrolled, as in a browser.
    function stubWindowScroll() {
      let top = 0;
      Object.defineProperty(document.documentElement, "scrollHeight", { configurable: true, value: 20000 });
      vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(() => {
        const y = -window.scrollY;
        return { top: y, bottom: y, left: 0, right: 0, width: 0, height: 0, x: y, y, toJSON: () => ({}) } as DOMRect;
      });
      const scrollTo = (options: ScrollToOptions | number) => {
        top = typeof options === "number" ? options : (options.top ?? 0);
        Object.defineProperty(window, "scrollY", { configurable: true, value: top });
        window.dispatchEvent(new Event("scroll"));
      };
      window.scrollTo = scrollTo as typeof window.scrollTo;
      return { scrollBy: (value: number) => act(() => scrollTo(value)), top: () => top };
    }

    async function openBigLevel() {
      stubVirtualLayout(30);
      const scroll = stubWindowScroll();
      localStorage.setItem("hypatia.viewSettings.explorer.expanded", JSON.stringify(["/100", "/100/5"]));
      const fetchMock = mockFetch([
        {
          match: "/api/v1/assets",
          respond: (url) => {
            const params = new URL(url, "http://x").searchParams;
            const parent = params.get("parentId");
            if (parent === null) return jsonResponse(200, page([database]));
            if (parent === "100") return jsonResponse(200, page([BIG_SCHEMA]));
            const from = (Number(params.get("page")) - 1) * 100;
            return jsonResponse(200, page(tables(from, Math.min(100, 450 - from)), 450));
          },
        },
      ]);
      vi.stubGlobal("fetch", fetchMock);
      const user = userEvent.setup();
      renderExplorer();
      await screen.findByRole("treeitem", { name: /billing/ });
      for (let more = 0; more < 2; more += 1) await user.click(await screen.findByRole("button", { name: "Show 100 more" }));
      // Three pages make 300 tables: past the threshold only a window of the rows is mounted.
      await waitFor(() => expect(assetCalls(fetchMock).filter((url) => url.searchParams.get("parentId") === "5")).toHaveLength(3));
      await waitFor(() => expect(mountedItems().length).toBeLessThan(80));
      return { user, scroll };
    }

    test("End and Home scroll the target row into the window before focusing it", async () => {
      const { user } = await openBigLevel();
      expect(mountedItems().length).toBeGreaterThan(0);
      expect(screen.queryByRole("treeitem", { name: /Show 100 more/ })).not.toBeInTheDocument();

      (await screen.findByRole("treeitem", { name: /billing/ })).focus();
      await user.keyboard("{End}");
      await waitFor(() => expect(screen.getByRole("treeitem", { name: /Show 100 more/ })).toHaveFocus());

      await user.keyboard("{Home}");
      await waitFor(() => expect(screen.getByRole("treeitem", { name: /billing/ })).toHaveFocus());
    });

    test("when the active row is scrolled out of the window the first mounted row is the tab stop", async () => {
      const { scroll } = await openBigLevel();
      const first = await screen.findByRole("treeitem", { name: /billing/ });
      first.focus();
      expect(first).toHaveAttribute("tabindex", "0");

      await scroll.scrollBy(6000);
      await waitFor(() => expect(screen.queryByRole("treeitem", { name: /billing/ })).not.toBeInTheDocument());
      const stops = mountedItems().filter((item) => item.getAttribute("tabindex") === "0");
      expect(stops).toHaveLength(1);
      expect(stops[0]).toBe(mountedItems()[0]);
    });
  });
});
