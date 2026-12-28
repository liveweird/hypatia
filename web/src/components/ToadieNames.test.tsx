import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import i18n from "../i18n";
import { asset, toadieReference, toadieSettings } from "../test/assetFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { act, renderWithProviders, screen, waitFor, within } from "../test/render";
import { formatDateTime } from "../utils/relativeTime";
import AssetToadieCard from "./AssetToadieCard";

// The names of entities that the server's copy of Toadie gives: on the card, in the search when linking, and after a new reading.

afterEach(async () => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  await i18n.changeLanguage("en");
});

const ADDRESS = "https://toadie.example.test";
const AT = Date.UTC(2026, 11, 28, 13, 5);
const ENTITIES = [
  { blueprint: "resource", identifier: "orders-db", title: "Orders database" },
  { blueprint: "service", identifier: "checkout", title: null },
];

type Reference = ReturnType<typeof toadieReference>;
type Entity = (typeof ENTITIES)[number] | { blueprint: string; identifier: string; title: string | null };

/** A server whose copy of Toadie, references and time of reading a test changes under the screen, as readings do. */
function setup({ references = [] as Reference[], entities = ENTITIES as Entity[], reading = true, extra = [] as MockRoute[] } = {}) {
  const state = { references, entities, lastSuccessAt: AT, truncated: false };
  const fetchMock = mockFetch([
    ...extra,
    {
      match: "/api/v1/toadie",
      respond: () =>
        jsonResponse(200, toadieSettings(ADDRESS, reading ? { enabled: true, lastSuccessAt: state.lastSuccessAt } : {})),
    },
    { match: "/api/v1/assets/10/toadie-references", respond: () => jsonResponse(200, { items: state.references }) },
    {
      match: "/api/v1/toadie/entities",
      respond: (url) => {
        const q = (new URL(url, "http://x").searchParams.get("q") ?? "").toLowerCase();
        const items = state.entities.filter((e) => `${e.title ?? ""} ${e.identifier} ${e.blueprint}`.toLowerCase().includes(q));
        return jsonResponse(200, { copyRead: reading, items: reading ? items : [], truncated: state.truncated });
      },
    },
    { method: "POST", match: "/api/v1/assets/10/toadie-references", respond: () => jsonResponse(201, toadieReference({ id: 8 })) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, state };
}

type Setup = ReturnType<typeof setup>;
const paths = (fetchMock: Setup["fetchMock"], path: string) => fetchMock.mock.calls.filter(([url]) => String(url).split("?")[0] === path);
const searched = (fetchMock: Setup["fetchMock"]) =>
  paths(fetchMock, "/api/v1/toadie/entities").map(([url]) => new URL(String(url), "http://x").searchParams.get("q"));
const posted = (fetchMock: Setup["fetchMock"]) => {
  const call = fetchMock.mock.calls.find(([, init]) => init?.method === "POST");
  return call ? (JSON.parse(String(call[1]?.body)) as Record<string, unknown>) : undefined;
};

const card = () => renderWithProviders(<AssetToadieCard asset={asset()} />);

async function openDialog(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole("button", { name: "Add a reference" }));
  return within(await screen.findByRole("dialog"));
}
const findBox = (dialog: Awaited<ReturnType<typeof openDialog>>) => dialog.findByRole("combobox", { name: "Find in Toadie" });
const blueprintBox = (dialog: Awaited<ReturnType<typeof openDialog>>) => dialog.getByRole("textbox", { name: /Blueprint/ });
const identifierBox = (dialog: Awaited<ReturnType<typeof openDialog>>) => dialog.getByRole("textbox", { name: /Identifier/ });

describe("The names of entities on the Toadie card", () => {
  test("a title leads, with blueprint and identifier below, and the link and the menu say both", async () => {
    setup({
      references: [toadieReference({ blueprint: "resource", identifier: "orders-db", title: "Orders database", toadieState: "CURRENT" })],
    });
    card();
    const link = await screen.findByRole("link", { name: "Open Orders database, resource / orders-db in Toadie (Same as)" });
    expect(link).toHaveTextContent(/^Orders database$/);
    expect(link).toHaveAttribute("href", "https://toadie.example.test/entities/resource/orders-db");
    expect(screen.getByText("resource / orders-db")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Operations for Orders database, resource / orders-db (Same as)" })).toBeInTheDocument();
    expect(screen.queryByText(/No longer in Toadie|Not found in Toadie/)).not.toBeInTheDocument();
  });

  test.each([
    ["repeats the identifier", "Orders-DB"],
    ["is blank", "   "],
    ["is made of characters that draw nothing", "\u200b\u202e"],
  ])("a title that %s leaves the names, once", async (_name, title) => {
    setup({ references: [toadieReference({ blueprint: "resource", identifier: "orders-db", title, toadieState: "CURRENT" })] });
    card();
    const link = await screen.findByRole("link", { name: "Open resource / orders-db in Toadie (Same as)" });
    expect(link).toHaveTextContent(/^resource \/ orders-db$/);
    expect(screen.getAllByText("resource / orders-db")).toHaveLength(1);
  });

  test("a title is plain text: markup is shown as written, a hidden character as a mark, and a name is not reordered by it", async () => {
    const title = `<img src=x onerror=alert(1)> **bold** \u202eevil ${"long".repeat(100)}`;
    setup({ references: [toadieReference({ blueprint: "resource", identifier: "orders-db", title, toadieState: "CURRENT" })] });
    card();
    const link = await screen.findByRole("link", { name: /^Open <img/ });
    expect(link).toHaveAccessibleName(
      `Open <img src=x onerror=alert(1)> **bold** evil ${"long".repeat(100)}, resource / orders-db in Toadie (Same as)`,
    );
    expect(link).toHaveTextContent("<img src=x onerror=alert(1)> **bold** evil longlong");
    expect(link.querySelector("img:not([role])")).toBeNull();
    expect(within(link).getByRole("img", { name: /U\+202E/ })).toBeInTheDocument();
    expect(link).toHaveStyle({ overflowWrap: "anywhere" });
  });

  test("an entity that is gone says since when, is no link, and its menu and confirmation say so", async () => {
    const goneSince = Date.UTC(2026, 11, 20, 9, 30);
    setup({
      references: [
        toadieReference({ id: 1, blueprint: "resource", identifier: "orders-db", title: "Orders database", toadieState: "GONE", goneSince }),
        toadieReference({ id: 2, blueprint: "resource", identifier: "orders-db", title: null, toadieState: "CURRENT" }),
        toadieReference({
          id: 3,
          identifier: "old",
          toadieState: "GONE",
          inherited: true,
          asset: { ...toadieReference().asset, id: 1, name: "billing" },
        }),
      ],
    });
    const user = userEvent.setup();
    card();
    expect(await screen.findByText(`No longer in Toadie since ${formatDateTime(goneSince, "en")}`)).toBeInTheDocument();
    expect(screen.getByText("No longer in Toadie")).toBeInTheDocument();
    expect(screen.getByText("Orders database")).toBeInTheDocument();
    // Only the new entity under the same names, and where the inherited one is said, are links.
    expect(screen.getAllByRole("link").map((link) => link.getAttribute("href"))).toEqual([
      "https://toadie.example.test/entities/resource/orders-db",
      "/assets/1",
    ]);
    await user.click(
      screen.getByRole("button", { name: "Operations for Orders database, resource / orders-db (Same as, no longer in Toadie)" }),
    );
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    expect(
      await screen.findByText("This asset will no longer be said to be the same as Orders database, resource / orders-db (no longer in Toadie)."),
    ).toBeInTheDocument();
  });

  test("an entity that the last reading did not have says so and keeps its link", async () => {
    setup({ references: [toadieReference({ toadieState: "UNKNOWN" })] });
    card();
    expect(await screen.findByText("Not found in Toadie")).toBeInTheDocument();
    expect(screen.getByText(/the blueprint or identifier may be mistyped, or the entity is newer than that reading/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open dataset / invoices in Toadie (Same as)" })).toHaveAttribute(
      "href",
      "https://toadie.example.test/entities/dataset/invoices",
    );
  });

  test("the states are said in Polish", async () => {
    await i18n.changeLanguage("pl");
    setup({ references: [toadieReference({ toadieState: "GONE" })] });
    card();
    expect(await screen.findByText("Nie ma już w Toadie")).toBeInTheDocument();
  });
});

describe("Searching Toadie when a reference is added", () => {
  test("offers the first entities at once, and picking one fills in the two fields, which are saved", async () => {
    const user = userEvent.setup();
    const { fetchMock } = setup();
    card();
    const dialog = await openDialog(user);
    await user.click(await findBox(dialog));
    expect(await screen.findByRole("option", { name: "service / checkout" })).toBeInTheDocument();
    await user.click(screen.getByRole("option", { name: "Orders database, resource / orders-db" }));
    expect(blueprintBox(dialog)).toHaveValue("resource");
    expect(identifierBox(dialog)).toHaveValue("orders-db");
    expect(await findBox(dialog)).toHaveValue("Orders database, resource / orders-db");
    await user.click(dialog.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(posted(fetchMock)).toBeDefined());
    expect(posted(fetchMock)).toEqual({ kind: "SAME", blueprint: "resource", identifier: "orders-db", note: null });
  });

  test("searches once for what was typed, and says when more match than are listed", async () => {
    const user = userEvent.setup();
    const { fetchMock, state } = setup();
    card();
    const dialog = await openDialog(user);
    const box = await findBox(dialog);
    const more = "More entities match. Type more to narrow the list.";
    expect(dialog.queryByText(more)).not.toBeInTheDocument();
    state.truncated = true;
    await user.type(box, "orde");
    expect(await dialog.findByText(more)).toHaveAttribute("role", "status");
    expect(searched(fetchMock)).toContain("orde");
    expect(searched(fetchMock)).not.toContain("ord");
    state.truncated = false;
    await user.clear(box);
    await user.type(box, "nothing like it");
    expect(await screen.findByText("No matching entity in Toadie")).toBeInTheDocument();
    expect(dialog.queryByText(more)).not.toBeInTheDocument();
  });

  test("works from the keyboard", async () => {
    const user = userEvent.setup();
    setup();
    card();
    const dialog = await openDialog(user);
    const box = await findBox(dialog);
    await user.type(box, "check");
    await screen.findByRole("option", { name: "service / checkout" });
    await waitFor(() => expect(screen.queryByRole("option", { name: /Orders database/ })).not.toBeInTheDocument());
    await user.keyboard("{ArrowDown}{Enter}");
    expect(blueprintBox(dialog)).toHaveValue("service");
    expect(identifierBox(dialog)).toHaveValue("checkout");
    expect(screen.getByRole("dialog")).toBeInTheDocument();
  });

  test("typing over the fields drops the pick, so the search never names another entity than the fields", async () => {
    const user = userEvent.setup();
    const { fetchMock } = setup();
    card();
    const dialog = await openDialog(user);
    const box = await findBox(dialog);
    await user.click(box);
    await user.click(await screen.findByRole("option", { name: "Orders database, resource / orders-db" }));
    await user.type(identifierBox(dialog), "-new");
    expect(box).toHaveValue("");
    await user.click(dialog.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(posted(fetchMock)).toBeDefined());
    expect(posted(fetchMock)).toMatchObject({ blueprint: "resource", identifier: "orders-db-new" });
  });

  test("clearing the pick empties the fields and leaves the keyboard in the search", async () => {
    const user = userEvent.setup();
    setup();
    card();
    const dialog = await openDialog(user);
    const box = await findBox(dialog);
    await user.click(box);
    await user.click(await screen.findByRole("option", { name: "service / checkout" }));
    await user.click(dialog.getByRole("button", { name: "Clear the picked entity" }));
    expect(blueprintBox(dialog)).toHaveValue("");
    expect(identifierBox(dialog)).toHaveValue("");
    expect(box).toHaveValue("");
    expect(box).toHaveFocus();
    expect(dialog.getByRole("button", { name: "Save" })).toBeDisabled();
  });

  test("a pick replaces a pasted address that was refused, and pasting still fills the fields", async () => {
    const user = userEvent.setup();
    setup();
    card();
    const dialog = await openDialog(user);
    const box = await findBox(dialog);
    const link = dialog.getByRole("textbox", { name: "Toadie link" });
    await user.click(link);
    await user.paste("not an address");
    expect(dialog.getByText("This is not a web address.")).toBeInTheDocument();
    await user.click(box);
    await user.click(await screen.findByRole("option", { name: "service / checkout" }));
    expect(link).toHaveValue("");
    expect(dialog.getByRole("button", { name: "Save" })).toBeEnabled();
    await user.click(link);
    await user.paste("https://toadie.example.test/entities/dataset/newer-than-the-copy");
    expect(identifierBox(dialog)).toHaveValue("newer-than-the-copy");
    expect(box).toHaveValue("");
  });

  test("a search that fails says so, and the fields still take what is typed", async () => {
    const user = userEvent.setup();
    setup({ extra: [{ match: "/api/v1/toadie/entities", respond: () => jsonResponse(500, {}) }] });
    card();
    const dialog = await openDialog(user);
    await findBox(dialog);
    expect(await dialog.findByRole("alert")).toBeInTheDocument();
    await user.type(blueprintBox(dialog), "resource");
    await user.type(identifierBox(dialog), "orders-db");
    expect(dialog.getByRole("button", { name: "Save" })).toBeEnabled();
  });

  test("is not offered where the server has no copy of Toadie: the dialog is as it was", async () => {
    const user = userEvent.setup();
    const { fetchMock } = setup({ reading: false });
    card();
    const dialog = await openDialog(user);
    await waitFor(() => expect(paths(fetchMock, "/api/v1/toadie/entities")).toHaveLength(1));
    await act(async () => {});
    expect(dialog.queryByRole("combobox", { name: "Find in Toadie" })).not.toBeInTheDocument();
    expect(dialog.getAllByRole("textbox").map((field) => field.getAttribute("value") ?? "")).toHaveLength(4);
    expect(dialog.queryByRole("status")).not.toBeInTheDocument();
  });
});

describe("Names after a later reading of Toadie", () => {
  const renamed = (title: string) =>
    toadieReference({ blueprint: "resource", identifier: "orders-db", title, toadieState: "CURRENT" });

  const poll = () => act(() => vi.advanceTimersByTimeAsync(31_000));

  test("are read again when the time of the last good reading moves, and only then", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { fetchMock, state } = setup({ references: [renamed("Orders database")] });
    card();
    await screen.findByText("Orders database");
    state.references = [renamed("Orders store")];
    await poll();
    expect(paths(fetchMock, "/api/v1/assets/10/toadie-references")).toHaveLength(1);
    state.lastSuccessAt = AT + 60_000;
    await poll();
    expect(await screen.findByText("Orders store")).toBeInTheDocument();
    expect(paths(fetchMock, "/api/v1/assets/10/toadie-references")).toHaveLength(2);
  });

  test("leave what is typed and where the keyboard is, and the search offers the new names", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    const { state } = setup({ references: [renamed("Orders database")] });
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(<AssetToadieCard asset={asset()} />, { queryClient });
    const dialog = await openDialog(user);
    await findBox(dialog);
    const note = dialog.getByRole("textbox", { name: "Note" });
    await user.type(note, "half a sentence");
    state.references = [renamed("Orders store")];
    state.entities = [{ blueprint: "resource", identifier: "orders-db", title: "Orders store" }];
    state.lastSuccessAt = AT + 60_000;
    await poll();
    expect(await screen.findByText("Orders store")).toBeInTheDocument();
    expect(note).toHaveValue("half a sentence");
    expect(note).toHaveFocus();
    await user.click(await findBox(dialog));
    expect(await screen.findByRole("option", { name: "Orders store, resource / orders-db" })).toBeInTheDocument();
  });
});
