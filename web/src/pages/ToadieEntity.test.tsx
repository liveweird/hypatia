import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Link, Route, Routes } from "react-router-dom";
import ToadieEntity from "./ToadieEntity";
import { asset, inheritedOwner, ownerRef, page, toadieMatch, toadieMatchPage, toadieSettings } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { formatDateTime } from "../utils/relativeTime";

afterEach(() => vi.unstubAllGlobals());

const ADDRESS = "https://toadie.example.test";

function setup({
  address = ADDRESS as string | null,
  matches = [] as ReturnType<typeof toadieMatch>[],
  extra = [] as MockRoute[],
  entity = {} as Parameters<typeof toadieMatchPage>[1],
} = {}) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(address) } },
    // As the server does: the entity is that of the names asked for.
    {
      match: "/api/v1/toadie-references",
      respond: (url) => {
        const asked = new URL(url, "http://x").searchParams;
        const names = { blueprint: asked.get("blueprint") ?? "", identifier: asked.get("identifier") ?? "" };
        return jsonResponse(200, toadieMatchPage(matches, { ...names, ...entity }));
      },
    },
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page([asset({ id: 30, name: "orders", path: "billing.public.orders" })])) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function renderEntity(route = "/toadie/resource/orders-db") {
  return renderWithProviders(
    <Routes>
      <Route path="/toadie/:blueprint/:identifier" element={<ToadieEntity />} />
    </Routes>,
    { route },
  );
}

const lookups = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.filter(([url]) => String(url).startsWith("/api/v1/toadie-references?")).map(([url]) => new URL(String(url), "http://x"));

describe("The page that Toadie opens", () => {
  test("names the entity, and says plainly that nothing is linked yet, which is not an error", async () => {
    setup();
    renderEntity();
    expect(await screen.findByRole("heading", { level: 2, name: "resource / orders-db in Hypatia" })).toBeInTheDocument();
    expect(await screen.findByText("Nothing is linked to resource / orders-db yet.")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("closes with the state of reading Toadie, from one request, also where the deployment gives no address", async () => {
    const fetchMock = setup({
      extra: [{ match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(null, { enabled: true }) } }],
    });
    renderEntity();
    expect(await screen.findByText("Nothing has been read from Toadie yet.")).toBeInTheDocument();
    expect(fetchMock.mock.calls.filter(([url]) => String(url) === "/api/v1/toadie")).toHaveLength(1);
  });

  test("asks with the two keys as separate query values, and an encoded slash is decoded once, never twice", async () => {
    const fetchMock = setup();
    renderEntity("/toadie/resource/team%2Fpayments%2Bx%252F");
    await screen.findByText(/Nothing is linked to/);
    const [lookup] = lookups(fetchMock);
    // The router decoded the path once: the identifier is `team/payments+x%2F`. buildQuery encodes each exactly once.
    expect(lookup.searchParams.get("blueprint")).toBe("resource");
    expect(lookup.searchParams.get("identifier")).toBe("team/payments+x%2F");
    expect(lookup.search).toContain("identifier=team%2Fpayments%2Bx%252F");
  });

  test("lists what is linked in two groups, each row a link to the asset with its kind, classifications, owner and contact, and note", async () => {
    setup({
      matches: [
        toadieMatch({
          id: 1,
          kind: "SAME",
          note: "the orders store",
          asset: asset({
            id: 30,
            name: "orders",
            path: "billing.public.orders",
            classifications: [classificationRef({ id: 1, key: "confidential", name: "Confidential" })],
            owner: ownerRef(),
          }),
        }),
        toadieMatch({
          id: 2,
          kind: "USED_BY",
          asset: asset({ id: 31, kind: "SCHEMA", name: "public", path: "billing.public", tableType: null, inheritedOwner: inheritedOwner() }),
        }),
      ],
    });
    renderEntity();

    const same = await screen.findByRole("table", { name: "Same as" });
    const row = within(same).getByRole("row", { name: /orders/ });
    expect(within(row).getByRole("link", { name: "orders" })).toHaveAttribute("href", "/assets/30");
    expect(within(row).getByText(/^Table · billing \/ public$/)).toBeInTheDocument();
    expect(within(row).getByText("Confidential")).toBeInTheDocument();
    expect(within(row).getByText("Payments squad")).toBeInTheDocument();
    expect(within(row).getByText("#payments")).toBeInTheDocument();
    expect(within(row).getByText("the orders store")).toBeInTheDocument();
    expect(within(row).getByText(/Said by Alice Admin/)).toBeInTheDocument();

    const used = screen.getByRole("table", { name: "Used by" });
    expect(within(used).getByRole("link", { name: "public" })).toHaveAttribute("href", "/assets/31");
    expect(within(used).getByText(/^Schema · billing$/)).toBeInTheDocument();
    expect(within(used).getByText("Payments squad")).toBeInTheDocument();
    expect(screen.getAllByRole("heading", { level: 3 }).map((heading) => heading.textContent)).toEqual(["Same as", "Used by"]);
  });

  test("the owner that Toadie gives an asset is shown as its own, before the one from above", async () => {
    setup({
      matches: [
        toadieMatch({
          id: 1,
          asset: asset({
            id: 30,
            name: "orders",
            toadieOwner: { owner: ownerRef({ name: "Ledger team", contact: "#ledger" }), team: { identifier: "ledger", title: "Ledger" } },
            inheritedOwner: inheritedOwner({}, { name: "Platform" }),
          }),
        }),
      ],
    });
    renderEntity();
    const row = within(await screen.findByRole("table", { name: "Same as" })).getByRole("row", { name: /orders/ });
    expect(within(row).getByText("Ledger team").closest(".mantine-Badge-root")).toBeNull();
    expect(within(row).getByText("#ledger")).toBeInTheDocument();
    expect(within(row).queryByText("Platform")).not.toBeInTheDocument();
  });

  test("going from one entity to another starts again on page one", async () => {
    const fetchMock = setup({
      extra: [
        {
          match: "/api/v1/toadie-references",
          respond: (url) => {
            const asked = new URL(url, "http://x").searchParams;
            const names = { blueprint: asked.get("blueprint") ?? "", identifier: asked.get("identifier") ?? "" };
            return jsonResponse(200, { ...toadieMatchPage([toadieMatch({ id: 1 })], names), pageSize: 25, total: 60 });
          },
        },
      ],
    });
    renderWithProviders(
      <>
        <Link to="/toadie/service/checkout">another</Link>
        <Routes>
          <Route path="/toadie/:blueprint/:identifier" element={<ToadieEntity />} />
        </Routes>
      </>,
      { route: "/toadie/resource/orders-db" },
    );
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "2" }));
    await waitFor(() => expect(lookups(fetchMock).at(-1)?.searchParams.get("page")).toBe("2"));
    await user.click(screen.getByRole("link", { name: "another" }));
    await screen.findByRole("heading", { level: 2, name: "service / checkout in Hypatia" });
    await waitFor(() => expect(lookups(fetchMock).at(-1)?.searchParams.get("identifier")).toBe("checkout"));
    expect(lookups(fetchMock).at(-1)?.searchParams.get("page")).toBe("1");
  });

  test("a page that no longer has any entries goes to the last one that has", async () => {
    const fetchMock = setup({
      extra: [
        {
          match: "/api/v1/toadie-references",
          respond: (url) =>
            new URL(String(url), "http://x").searchParams.get("page") === "3"
              ? jsonResponse(200, { ...toadieMatchPage([]), page: 3, pageSize: 25, total: 30 })
              : jsonResponse(200, { ...toadieMatchPage([toadieMatch({ id: 1 })]), pageSize: 25, total: 60 }),
        },
      ],
    });
    renderEntity();
    await userEvent.setup().click(await screen.findByRole("button", { name: "3" }));
    await waitFor(() => expect(lookups(fetchMock).at(-1)?.searchParams.get("page")).toBe("2"));
    expect(await screen.findByRole("table", { name: "Same as" })).toBeInTheDocument();
  });

  test("a single match is shown, never redirected to", async () => {
    setup({ matches: [toadieMatch({ asset: asset({ id: 30, name: "orders", path: "billing.public.orders" }) })] });
    renderEntity();
    expect(await screen.findByRole("table", { name: "Same as" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 2 })).toHaveTextContent("resource / orders-db in Hypatia");
  });

  test("an asset that its database no longer has is marked", async () => {
    setup({ matches: [toadieMatch({ asset: asset({ id: 30, name: "orders", state: "REMOVED" }) })] });
    renderEntity();
    const row = within(await screen.findByRole("table", { name: "Same as" })).getByRole("row", { name: /orders/ });
    expect(within(row).getByText("Gone from the database")).toBeInTheDocument();
  });

  test("with the address of Toadie it offers to open the entity there and to link it, also when something is linked already", async () => {
    setup({ matches: [toadieMatch()] });
    renderEntity("/toadie/a%2Fb/it's+1");
    const open = await screen.findByRole("link", { name: "Open in Toadie" });
    expect(open).toHaveAttribute("href", "https://toadie.example.test/entities/view?blueprint=a%2Fb&identifier=it%27s%2B1");
    expect(open).toHaveAttribute("target", "_blank");
    expect(open).toHaveAttribute("rel", "noopener noreferrer");
    expect(screen.getByRole("button", { name: "Link it" })).toBeInTheDocument();
  });

  test("without the address it still says what is linked, but cannot open Toadie and cannot link, because the asset page would show nothing", async () => {
    const fetchMock = setup({ address: null, matches: [toadieMatch()] });
    renderEntity();
    await screen.findByRole("table", { name: "Same as" });
    expect(screen.queryByRole("link", { name: "Open in Toadie" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Link it" })).not.toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url]) => String(url) === "/api/v1/toadie")).toBe(true);
  });

  test("an empty answer without the address has no hint about linking", async () => {
    setup({ address: null });
    renderEntity();
    await screen.findByText(/Nothing is linked to/);
    expect(screen.queryByText(/with "Link it"/)).not.toBeInTheDocument();
  });

  test("a failed read is said, never as an empty state", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(ADDRESS) } },
        { match: "/api/v1/toadie-references", respond: { status: 500, body: {} } },
      ]),
    );
    renderEntity();
    expect(await screen.findByText("What is linked to this entity could not be loaded")).toBeInTheDocument();
    expect(screen.queryByText(/Nothing is linked to/)).not.toBeInTheDocument();
  });

  test("links the entity to a table picked here, with the entity fixed, and the page reads again", async () => {
    const user = userEvent.setup();
    let saved = false;
    const created = toadieMatch({ id: 9, asset: asset({ id: 30, name: "orders", path: "billing.public.orders" }) });
    const fetchMock = setup({
      extra: [
        {
          method: "POST",
          match: "/api/v1/assets/30/toadie-references",
          respond: () => {
            saved = true;
            return jsonResponse(201, { id: 9 });
          },
        },
        { match: "/api/v1/toadie-references", respond: () => jsonResponse(200, toadieMatchPage(saved ? [created] : [])) },
      ],
    });
    renderEntity();
    await user.click(await screen.findByRole("button", { name: "Link it" }));
    const dialog = await screen.findByRole("dialog", { name: "Link this entity to an asset" });
    const entity = within(dialog).getByRole("textbox", { name: "Entity of Toadie" });
    expect(entity).toHaveValue("resource / orders-db");
    expect(entity).toHaveAttribute("readonly");
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();

    await user.click(within(dialog).getByRole("combobox", { name: /^Asset/ }));
    await user.click(await screen.findByRole("option", { name: "billing.public.orders" }));
    await user.click(within(dialog).getByRole("combobox", { name: "The asset is" }));
    await user.click(await screen.findByRole("option", { name: "Used by this entity" }));
    await user.type(within(dialog).getByRole("textbox", { name: "Note" }), "reads it nightly");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));

    await waitFor(() => expect(saved).toBe(true));
    const post = fetchMock.mock.calls.find(([url, init]) => String(url) === "/api/v1/assets/30/toadie-references" && init?.method === "POST");
    expect(JSON.parse(String(post?.[1]?.body))).toEqual({ kind: "USED_BY", blueprint: "resource", identifier: "orders-db", note: "reads it nightly" });
    expect(await screen.findByRole("table", { name: "Same as" })).toBeInTheDocument();
    expect(lookups(fetchMock).length).toBeGreaterThanOrEqual(2);
  });

  test("picking an asset does not search for its path, so the others are still offered", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderEntity();
    await user.click(await screen.findByRole("button", { name: "Link it" }));
    const dialog = await screen.findByRole("dialog", { name: "Link this entity to an asset" });
    const searched = () =>
      fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x")).filter((url) => url.pathname === "/api/v1/assets");
    await user.type(within(dialog).getByRole("combobox", { name: /^Asset/ }), "ord");
    await waitFor(() => expect(searched().at(-1)?.searchParams.get("q")).toBe("ord"));
    await user.click(await screen.findByRole("option", { name: "billing.public.orders" }));
    await new Promise((resolve) => setTimeout(resolve, 500)); // longer than the field waits before it searches
    expect(searched().map((url) => url.searchParams.get("q"))).not.toContain("billing.public.orders");
  });

  test("a column cannot be picked: only a database, a schema or a table is offered", async () => {
    const user = userEvent.setup();
    setup();
    renderEntity();
    await user.click(await screen.findByRole("button", { name: "Link it" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("combobox", { name: "Kind of asset" }));
    expect((await screen.findAllByRole("option")).map((option) => option.textContent)).toEqual(["Table", "Schema", "Database"]);
  });

  test("a refusal of the link is said in the dialog", async () => {
    const user = userEvent.setup();
    setup({ extra: [{ method: "POST", match: "/api/v1/assets/30/toadie-references", respond: { status: 409, body: { title: "x", status: 409 } } }] });
    renderEntity();
    await user.click(await screen.findByRole("button", { name: "Link it" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("combobox", { name: /^Asset/ }));
    await user.click(await screen.findByRole("option", { name: "billing.public.orders" }));
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByText("This asset already says this, or it already has 50 references of its own.")).toBeInTheDocument();
  });
});

describe("The entity on the page that Toadie opens, where the server reads Toadie", () => {
  const titled = { title: "Orders database", toadieState: "CURRENT" } as const;

  test.each([
    ["with something linked", [toadieMatch()]],
    ["with nothing linked", []],
  ])("is named after its title, with blueprint and identifier below, %s", async (_name, matches) => {
    setup({ matches, entity: titled });
    renderEntity();
    expect(await screen.findByRole("heading", { level: 2, name: "Orders database in Hypatia" })).toBeInTheDocument();
    expect(screen.getByText(/^resource \/ orders-db, an entity of Toadie,/)).toBeInTheDocument();
    expect(screen.queryByText(/No longer in Toadie|Not found in Toadie/)).not.toBeInTheDocument();
  });

  test("a title that only repeats the identifier is not said twice", async () => {
    setup({ entity: { title: "Orders-DB", toadieState: "CURRENT" } });
    renderEntity();
    await screen.findByText("Nothing is linked to resource / orders-db yet.");
    expect(screen.getByRole("heading", { level: 2 })).toHaveTextContent("resource / orders-db in Hypatia");
    expect(screen.queryByText(/Orders-DB/)).not.toBeInTheDocument();
  });

  test("takes the spelling of the copy for the names and for the way to Toadie", async () => {
    setup({ entity: { blueprint: "Resource", identifier: "Orders-DB", toadieState: "CURRENT" } });
    renderEntity();
    expect(await screen.findByRole("heading", { level: 2, name: "Resource / Orders-DB in Hypatia" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open in Toadie" })).toHaveAttribute(
      "href",
      "https://toadie.example.test/entities/Resource/Orders-DB",
    );
  });

  test("says that it is no longer in Toadie and offers no way there, but still to link it", async () => {
    const goneSince = Date.UTC(2026, 11, 20, 9, 30);
    setup({ matches: [toadieMatch()], entity: { ...titled, toadieState: "GONE", goneSince } });
    renderEntity();
    expect(await screen.findByText(`No longer in Toadie since ${formatDateTime(goneSince, "en")}`)).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 2 })).toHaveTextContent("Orders database in Hypatia");
    expect(screen.queryByRole("link", { name: "Open in Toadie" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Link it" })).toBeInTheDocument();
  });

  test("says that the last reading had no such entity, and keeps the way to Toadie", async () => {
    setup({ entity: { toadieState: "UNKNOWN" } });
    renderEntity();
    expect(await screen.findByText("Not found in Toadie")).toBeInTheDocument();
    expect(screen.getByText(/The last reading of Toadie has no such entity/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open in Toadie" })).toBeInTheDocument();
  });

  test("keeps the entity's name while another page of what is linked is read", async () => {
    let answer: (response: Response) => void = () => {};
    setup({
      extra: [
        {
          match: "/api/v1/toadie-references",
          respond: (url) =>
            new URL(String(url), "http://x").searchParams.get("page") === "2"
              ? new Promise<Response>((resolve) => (answer = resolve))
              : jsonResponse(200, { ...toadieMatchPage([toadieMatch({ id: 1 })], titled), pageSize: 25, total: 60 }),
        },
      ],
    });
    renderEntity();
    await userEvent.setup().click(await screen.findByRole("button", { name: "2" }));
    expect(screen.getByRole("heading", { level: 2 })).toHaveTextContent("Orders database in Hypatia");
    answer(jsonResponse(200, { ...toadieMatchPage([toadieMatch({ id: 2 })], titled), page: 2, pageSize: 25, total: 60 }));
    expect(await screen.findByRole("table", { name: "Same as" })).toBeInTheDocument();
  });
});
