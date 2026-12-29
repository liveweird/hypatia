import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import AssetToadieCard from "./AssetToadieCard";
import { asset, column, ref, toadieReference, toadieSettings } from "../test/assetFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";

afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

const ADDRESS = "https://toadie.example.test";

function setup({ address = ADDRESS as string | null, references = [] as ReturnType<typeof toadieReference>[], extra = [] as MockRoute[], id = 10 } = {}) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(address) } },
    { match: `/api/v1/assets/${id}/toadie-references`, respond: () => jsonResponse(200, { items: references }) },
    // A server with no copy of Toadie: the add dialog offers no search.
    { match: "/api/v1/toadie/entities", respond: () => jsonResponse(200, { copyRead: false, items: [], truncated: false }) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const callsTo = (fetchMock: ReturnType<typeof setup>, method: string, path: string) =>
  fetchMock.mock.calls.filter(([url, init]) => String(url) === path && (init?.method ?? "GET") === method);
const bodyOf = (fetchMock: ReturnType<typeof setup>, method: string, path: string) => {
  const call = callsTo(fetchMock, method, path)[0];
  return call ? (JSON.parse(String(call[1]?.body)) as Record<string, unknown>) : undefined;
};

describe("The Toadie card", () => {
  test("says who uses what a \"same as\" means, its own or said above, and nothing for a \"used by\"", async () => {
    const service = { blueprint: "service", identifier: "checkout", title: "Checkout service", teams: [], relations: ["uses"] };
    setup({
      references: [
        toadieReference({ id: 1, identifier: "own", toadieState: "CURRENT", usedByTotal: 1, usedBy: [service] }),
        toadieReference({ id: 2, identifier: "above", inherited: true, toadieState: "CURRENT", usedByTotal: 0 }),
        toadieReference({ id: 3, identifier: "other", kind: "USED_BY", toadieState: "CURRENT" }),
      ],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    expect(await screen.findByRole("list", { name: "Uses it, according to Toadie:" })).toHaveTextContent("Checkout service (uses)");
    expect(screen.getAllByRole("list")).toHaveLength(1);
    expect(screen.getByText("Toadie names nobody who uses it.")).toBeInTheDocument();
    expect(screen.getAllByText(/who uses it|Uses it/)).toHaveLength(2);
  });

  test("is not drawn, and asks for no reference, where no address of Toadie is set", async () => {
    const fetchMock = setup({ address: null });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await waitFor(() => expect(callsTo(fetchMock, "GET", "/api/v1/toadie")).toHaveLength(1));
    expect(screen.queryByText("Toadie")).not.toBeInTheDocument();
    expect(callsTo(fetchMock, "GET", "/api/v1/assets/10/toadie-references")).toHaveLength(0);
  });

  test("closes with how old the server's copy of Toadie is, from the one request that gives the address", async () => {
    const fetchMock = setup({
      extra: [{ match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(ADDRESS, { enabled: true, lastSuccessAt: 0 }) } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    expect(await screen.findByText(/^Toadie as of /)).toBeInTheDocument();
    expect(callsTo(fetchMock, "GET", "/api/v1/toadie")).toHaveLength(1);
  });

  test("says nothing yet, when nothing is said", async () => {
    setup();
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    expect(await screen.findByRole("heading", { name: "Toadie" })).toBeInTheDocument();
    expect(await screen.findByText("Nothing is said about Toadie yet.")).toBeInTheDocument();
    // A server that does not read Toadie adds nothing to the card.
    expect(screen.queryByRole("group", { name: "State of reading Toadie" })).not.toBeInTheDocument();
  });

  test("groups the references as same as and used by, each a link that opens Toadie in a new tab, with who said it and the note", async () => {
    setup({
      references: [
        toadieReference({ id: 1, kind: "USED_BY", blueprint: "service", identifier: "checkout", note: "reads it nightly" }),
        toadieReference({ id: 2, kind: "SAME", blueprint: "dataset", identifier: "invoices" }),
        toadieReference({ id: 3, kind: "SAME", blueprint: "a/b", identifier: "it's" }),
      ],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    const same = await screen.findByRole("link", { name: "Open dataset / invoices in Toadie (Same as)" });
    expect(same).toHaveAttribute("href", "https://toadie.example.test/entities/dataset/invoices");
    expect(same).toHaveAttribute("target", "_blank");
    expect(same).toHaveAttribute("rel", "noopener noreferrer");
    expect(screen.getByRole("link", { name: "Open service / checkout in Toadie (Used by)" })).toHaveAttribute(
      "href",
      "https://toadie.example.test/entities/service/checkout",
    );
    // A part the path cannot carry takes the query form, encoded.
    expect(screen.getByRole("link", { name: "Open a/b / it's in Toadie (Same as)" })).toHaveAttribute(
      "href",
      "https://toadie.example.test/entities/view?blueprint=a%2Fb&identifier=it%27s",
    );
    const labels = screen.getAllByText(/^(Same as|Used by)$/).map((node) => node.textContent);
    expect(labels).toEqual(["Same as", "Used by"]);
    expect(screen.getAllByText("Said by Alice Admin")).toHaveLength(3);
    expect(screen.getByText("reads it nightly")).toBeInTheDocument();
  });

  test("says that an agent added a reference, and says it of no other", async () => {
    setup({
      references: [
        toadieReference({ id: 1, identifier: "by-agent", byAgent: true, createdByName: "profiler" }),
        toadieReference({ id: 2, identifier: "by-person" }),
      ],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    expect(await screen.findByText("Said by profiler via an agent")).toBeInTheDocument();
    expect(screen.getByText("Said by Alice Admin")).toBeInTheDocument();
  });

  test("a reference said above shows where, links there, and is changed only there", async () => {
    setup({
      references: [
        toadieReference({
          id: 4,
          blueprint: "resource",
          identifier: "billing-db",
          inherited: true,
          asset: ref({ id: 1, kind: "DATABASE", name: "billing", path: "billing", schemaId: null, tableId: null }),
        }),
        toadieReference({ id: 5, identifier: "invoices" }),
      ],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await screen.findByRole("link", { name: "Open resource / billing-db in Toadie (Same as)" });
    expect(screen.getByText("Said on")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "billing" })).toHaveAttribute("href", "/assets/1");
    expect(screen.queryByRole("button", { name: "Operations for resource / billing-db (Same as)" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Operations for dataset / invoices (Same as)" })).toBeInTheDocument();
  });

  test("one entity that is both the same as and used by has links and menus that tell the two apart", async () => {
    setup({
      references: [
        toadieReference({ id: 1, kind: "SAME", blueprint: "service", identifier: "checkout" }),
        toadieReference({ id: 2, kind: "USED_BY", blueprint: "service", identifier: "checkout" }),
      ],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    expect(await screen.findByRole("link", { name: "Open service / checkout in Toadie (Same as)" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open service / checkout in Toadie (Used by)" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Operations for service / checkout (Same as)" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Operations for service / checkout (Used by)" })).toBeInTheDocument();
  });

  test("a column can add nothing and shows what is above it", async () => {
    setup({ id: 20, references: [toadieReference({ inherited: true, asset: ref({ id: 10, kind: "TABLE", name: "invoices" }) })] });
    renderWithProviders(<AssetToadieCard asset={column()} />);
    await screen.findByRole("link", { name: "Open dataset / invoices in Toadie (Same as)" });
    expect(screen.queryByRole("button", { name: "Add a reference" })).not.toBeInTheDocument();
    expect(screen.getByText(/A column has no references of its own\. These are the ones/)).toBeInTheDocument();
  });

  test("a column with nothing above it says so", async () => {
    setup({ id: 20 });
    renderWithProviders(<AssetToadieCard asset={column()} />);
    expect(await screen.findByText("Nothing above this column says anything about Toadie.")).toBeInTheDocument();
  });

  test("an asset that its database no longer has cannot be given a reference, as it cannot be given a link", async () => {
    setup();
    renderWithProviders(<AssetToadieCard asset={asset({ state: "REMOVED" })} />);
    await screen.findByText("Nothing is said about Toadie yet.");
    expect(screen.queryByRole("button", { name: "Add a reference" })).not.toBeInTheDocument();
  });

  test("a failed load is said, never as an empty card", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(ADDRESS) } },
        { match: "/api/v1/assets/10/toadie-references", respond: { status: 500, body: {} } },
      ]),
    );
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    expect(await screen.findByText("The Toadie references could not be loaded")).toBeInTheDocument();
    expect(screen.queryByText("Nothing is said about Toadie yet.")).not.toBeInTheDocument();
  });

  test("adds a reference from a blueprint and an identifier, with the kind and a note", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      extra: [{ method: "POST", match: "/api/v1/assets/10/toadie-references", respond: { status: 201, body: toadieReference({ id: 8 }) } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();
    await user.click(within(dialog).getByRole("combobox", { name: "This asset is" }));
    await user.click(await screen.findByRole("option", { name: "Used by this entity" }));
    await user.type(within(dialog).getByRole("textbox", { name: /Blueprint/ }), " service ");
    await user.type(within(dialog).getByRole("textbox", { name: /Identifier/ }), "checkout");
    await user.type(within(dialog).getByRole("textbox", { name: "Note" }), "reads it nightly");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "POST", "/api/v1/assets/10/toadie-references")).toBeDefined());
    expect(bodyOf(fetchMock, "POST", "/api/v1/assets/10/toadie-references")).toEqual({
      kind: "USED_BY",
      blueprint: "service",
      identifier: "checkout",
      note: "reads it nightly",
    });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("a pasted Toadie link fills in the blueprint and the identifier, in either public form", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      extra: [{ method: "POST", match: "/api/v1/assets/10/toadie-references", respond: { status: 201, body: toadieReference({ id: 8 }) } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    const link = within(dialog).getByRole("textbox", { name: "Toadie link" });
    await user.click(link);
    await user.paste("https://toadie.example.test/entities/resource/orders-db");
    expect(within(dialog).getByRole("textbox", { name: /Blueprint/ })).toHaveValue("resource");
    expect(within(dialog).getByRole("textbox", { name: /Identifier/ })).toHaveValue("orders-db");
    await user.clear(link);
    await user.click(link);
    await user.paste("https://toadie.example.test/entities/view?blueprint=repository&identifier=org%2Frepo");
    expect(within(dialog).getByRole("textbox", { name: /Blueprint/ })).toHaveValue("repository");
    expect(within(dialog).getByRole("textbox", { name: /Identifier/ })).toHaveValue("org/repo");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "POST", "/api/v1/assets/10/toadie-references")).toBeDefined());
    expect(bodyOf(fetchMock, "POST", "/api/v1/assets/10/toadie-references")).toEqual({
      kind: "SAME",
      blueprint: "repository",
      identifier: "org/repo",
      note: null,
    });
  });

  test("a pasted address that is not one of an entity of this Toadie says why, and blocks saving", async () => {
    const user = userEvent.setup();
    setup();
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    const link = within(dialog).getByRole("textbox", { name: "Toadie link" });
    await user.type(within(dialog).getByRole("textbox", { name: /Blueprint/ }), "resource");
    await user.type(within(dialog).getByRole("textbox", { name: /Identifier/ }), "orders-db");
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeEnabled();

    await user.click(link);
    await user.paste("orders-db");
    expect(within(dialog).getByText("This is not a web address.")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();

    await user.clear(link);
    await user.click(link);
    await user.paste("https://other.example.test/entities/resource/orders-db");
    expect(within(dialog).getByText("This address does not lie under https://toadie.example.test.")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();

    await user.clear(link);
    await user.click(link);
    await user.paste("https://toadie.example.test/blueprints/resource");
    expect(within(dialog).getByText(/This is not the address of an entity's page in Toadie/)).toBeInTheDocument();

    await user.clear(link);
    expect(within(dialog).queryByText(/This is not/)).not.toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeEnabled();
  });

  test.each([
    [409, "This asset already says this, or it already has 50 references of its own."],
    [404, "The asset or the reference no longer exists."],
    [400, /Either the asset is no longer in its database/],
  ])("a refusal of %i is said in words", async (status, message) => {
    const user = userEvent.setup();
    setup({ extra: [{ method: "POST", match: "/api/v1/assets/10/toadie-references", respond: { status, body: { title: "x", status } } }] });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByRole("textbox", { name: /Blueprint/ }), "resource");
    await user.type(within(dialog).getByRole("textbox", { name: /Identifier/ }), "orders-db");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByText("The reference was not saved")).toBeInTheDocument();
    expect(within(dialog).getByText(message)).toBeInTheDocument();
  });

  test.each([400, 404])("a refusal of %i, which may mean the asset changed meanwhile, reads the page's references again", async (status) => {
    const user = userEvent.setup();
    const fetchMock = setup({
      extra: [{ method: "POST", match: "/api/v1/assets/10/toadie-references", respond: { status, body: { title: "x", status } } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByRole("textbox", { name: /Blueprint/ }), "resource");
    await user.type(within(dialog).getByRole("textbox", { name: /Identifier/ }), "orders-db");
    expect(callsTo(fetchMock, "GET", "/api/v1/assets/10/toadie-references")).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await within(dialog).findByText("The reference was not saved");
    await waitFor(() => expect(callsTo(fetchMock, "GET", "/api/v1/assets/10/toadie-references")).toHaveLength(2));
  });

  test("a refusal of 409 leaves the page as it is", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      extra: [{ method: "POST", match: "/api/v1/assets/10/toadie-references", respond: { status: 409, body: { title: "x", status: 409 } } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByRole("textbox", { name: /Blueprint/ }), "resource");
    await user.type(within(dialog).getByRole("textbox", { name: /Identifier/ }), "orders-db");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await within(dialog).findByText("The reference was not saved");
    expect(callsTo(fetchMock, "GET", "/api/v1/assets/10/toadie-references")).toHaveLength(1);
  });

  test("a refusal because a reading of Toadie is being published says so, and not that a database is busy", async () => {
    const user = userEvent.setup();
    const body = { type: "urn:hypatia:database-busy", title: "Conflict", status: 409, databases: [] };
    setup({ extra: [{ method: "POST", match: "/api/v1/assets/10/toadie-references", respond: { status: 409, body } }] });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Add a reference" }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByRole("textbox", { name: /Blueprint/ }), "resource");
    await user.type(within(dialog).getByRole("textbox", { name: /Identifier/ }), "orders-db");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByText(/^What was just read from Toadie is being saved/)).toBeInTheDocument();
  });

  test("removing asks first, then deletes the reference", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      references: [toadieReference({ id: 6, kind: "USED_BY", blueprint: "service", identifier: "checkout" })],
      extra: [{ method: "DELETE", match: "/api/v1/toadie-references/6", respond: new Response(null, { status: 204 }) }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Operations for service / checkout (Used by)" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("This asset will no longer be said to be used by service / checkout.")).toBeInTheDocument();
    expect(callsTo(fetchMock, "DELETE", "/api/v1/toadie-references/6")).toHaveLength(0);
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(callsTo(fetchMock, "DELETE", "/api/v1/toadie-references/6")).toHaveLength(1));
  });

  test("a removal refused because a reading of Toadie is being published says that nothing was removed", async () => {
    const user = userEvent.setup();
    const body = { type: "urn:hypatia:database-busy", title: "Conflict", status: 409, databases: [] };
    setup({
      references: [toadieReference({ id: 6 })],
      extra: [{ method: "DELETE", match: "/api/v1/toadie-references/6", respond: { status: 409, body } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Operations for dataset / invoices (Same as)" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(await within(dialog).findByText(/is being saved, so nothing was removed\. Try again shortly\.$/)).toBeInTheDocument();
  });

  test("a removal that finds the reference gone says so", async () => {
    const user = userEvent.setup();
    setup({
      references: [toadieReference({ id: 6 })],
      extra: [{ method: "DELETE", match: "/api/v1/toadie-references/6", respond: { status: 404, body: { title: "x", status: 404 } } }],
    });
    renderWithProviders(<AssetToadieCard asset={asset()} />);
    await user.click(await screen.findByRole("button", { name: "Operations for dataset / invoices (Same as)" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(await within(dialog).findByText("The asset or the reference no longer exists.")).toBeInTheDocument();
  });
});

const tied = { id: 4, key: "payments", name: "Payments", contact: null };
const team = (identifier: string, { title = null as string | null, owner = null as typeof tied | null, inToadie = true } = {}) => ({
  identifier,
  title,
  owner,
  inToadie,
});
const SEVERAL = "Names several teams, so no owner follows";
const DIFFERENT = "The linked entities name different teams, so no owner follows";

/** Whether [first] stands before [second] on the card. */
const before = (first: Element, second: Element) => Boolean(first.compareDocumentPosition(second) & Node.DOCUMENT_POSITION_FOLLOWING);

/** The card of a table with these references, once their rows are drawn. */
async function drawn(references: ReturnType<typeof toadieReference>[], role: "ADMIN" | "USER" = "USER") {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify([role]));
  setup({ references });
  renderWithProviders(<AssetToadieCard asset={asset()} />);
  await screen.findByText("Same as", { exact: true });
}

const current = (id: number, teams: ReturnType<typeof team>[], overrides: Parameters<typeof toadieReference>[0] = {}) =>
  toadieReference({ id, identifier: `entity-${id}`, toadieState: "CURRENT", teams, ...overrides });

describe("Why no owner follows", () => {
  test("is not said where one team is named and an owner is tied to it, also by two references", async () => {
    await drawn([current(1, [team("payments", { owner: tied })]), current(2, [team("payments", { owner: tied })])], "ADMIN");
    expect(screen.queryByText(/no owner follows|is not tied/)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Owners" })).not.toBeInTheDocument();
  });

  test("is that several teams are named, with no link to Owners, where tying would change nothing", async () => {
    await drawn([current(1, [team("payments", { owner: tied }), team("retail")])], "ADMIN");
    expect(screen.getByText(SEVERAL)).toBeInTheDocument();
    expect(screen.queryByText(/is not tied/)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Owners" })).not.toBeInTheDocument();
  });

  test("is that the linked entities differ where two references of one asset name one each, said once after their rows", async () => {
    const schema = ref({ id: 2, kind: "SCHEMA", name: "public", path: "billing.public", schemaId: null, tableId: null });
    await drawn(
      [
        current(1, [team("payments", { owner: tied })]),
        current(2, [team("retail")]),
        current(3, [team("payments", { owner: tied })], { inherited: true, asset: schema }),
      ],
      "ADMIN",
    );
    const note = screen.getByText(DIFFERENT);
    // Beside the rows, under the name of their group: it is about no one of them.
    expect(note.parentElement).toBe(screen.getByText("Same as", { exact: true }).parentElement);
    expect(before(screen.getByRole("link", { name: /dataset \/ entity-2 / }), note)).toBe(true);
    expect(before(note, screen.getByRole("link", { name: /dataset \/ entity-3 / }))).toBe(true);
    expect(screen.queryByText(SEVERAL)).not.toBeInTheDocument();
    expect(screen.queryByText(/is not tied/)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Owners" })).not.toBeInTheDocument();
  });

  test("says that the entities differ after the asset's last row, also when that one is gone and names none", async () => {
    await drawn([
      current(1, [team("payments")]),
      current(2, [team("retail")]),
      toadieReference({ id: 3, identifier: "entity-3", toadieState: "GONE" }),
      current(4, [], { kind: "USED_BY" }),
    ]);
    const note = screen.getByText(DIFFERENT);
    expect(before(screen.getByText("dataset / entity-3"), note)).toBe(true);
    expect(before(note, screen.getByText("Used by", { exact: true }))).toBe(true);
  });

  test("says that a team Toadie does not have is not among its teams, with no link to Owners, which could not tie it", async () => {
    await drawn([current(1, [team("payments", { inToadie: false })])], "ADMIN");
    expect(screen.getByText("Team payments is not among the teams in Toadie, so no owner follows")).toBeInTheDocument();
    expect(screen.queryByText(/is not tied/)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Owners" })).not.toBeInTheDocument();
  });

  test("is said of the one entity that names several teams, under its row, also where another names another", async () => {
    await drawn([current(1, [team("payments"), team("retail")]), current(2, [team("platform")])]);
    const note = screen.getByText(SEVERAL);
    expect(before(note, screen.getByRole("link", { name: /dataset \/ entity-2 / }))).toBe(true);
    expect(screen.queryByText(DIFFERENT)).not.toBeInTheDocument();
    expect(screen.queryByText(/is not tied/)).not.toBeInTheDocument();
  });

  test("judges each asset by itself: the table's team and another of its schema are not several", async () => {
    const schema = ref({ id: 2, kind: "SCHEMA", name: "public", path: "billing.public", schemaId: null, tableId: null });
    await drawn([
      current(1, [team("payments", { owner: tied })]),
      current(2, [team("retail")], { inherited: true, asset: schema }),
    ]);
    expect(screen.getByText("Team retail is not tied to an owner")).toBeInTheDocument();
    expect(screen.queryByText(SEVERAL)).not.toBeInTheDocument();
    expect(screen.getAllByText(/is not tied/)).toHaveLength(1);
  });

  test("names a team tied to no owner by its title, with a link to Owners for an administrator", async () => {
    await drawn([current(1, [team("payments", { title: "Payments squad" })])], "ADMIN");
    expect(screen.getByText("Team Payments squad is not tied to an owner")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Owners" })).toHaveAttribute("href", "/owners");
  });

  test("gives anybody else no link to Owners", async () => {
    await drawn([current(1, [team("payments")])]);
    expect(screen.getByText("Team payments is not tied to an owner")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Owners" })).not.toBeInTheDocument();
  });

  test.each([
    ["Pay\u202Ements\n squad", "Team Payments squad is not tied to an owner"],
    ["\u200B\u200B", "Team payments is not tied to an owner"],
  ])("puts the title %j into its sentence as one line of what can be seen", async (title, sentence) => {
    await drawn([current(1, [team("payments", { title })])]);
    expect(screen.getByText(sentence)).toBeInTheDocument();
  });

  test("is not said where no team is named", async () => {
    await drawn([current(1, [])], "ADMIN");
    expect(screen.queryByText(/no owner follows|is not tied/)).not.toBeInTheDocument();
  });
});
