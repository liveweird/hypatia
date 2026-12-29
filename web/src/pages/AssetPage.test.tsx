import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import AssetPage from "./AssetPage";
import { asset, column, event, inheritedOwner, link, ownerRef, page, ref, toadieReference, toadieSettings } from "../test/assetFixtures";
import { classification, classificationRef } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { QueryClient } from "@tanstack/react-query";
import { notifications } from "@mantine/notifications";
import { OWNER_QUESTIONS_KEY } from "../hooks/useOwnerAnswer";
import { suggestion } from "../test/suggestionFixtures";
import type { Suggestion } from "../api/suggestions";

const OWNERS = [
  { ...ownerRef(), description: null, assetCount: 1 },
  { ...ownerRef({ id: 4, key: "retail", name: "Retail tribe", contact: null }), description: null, assetCount: 0 },
];

const COUNTS = { references: 0, referencedBy: 0, derivedFrom: 0, feeds: 0, duplicates: 0 };

function detail(a = asset(), keys: Array<{ kind: "PRIMARY_KEY"; name: string; columns: string[]; definition: null }> = []) {
  return jsonResponse(200, { asset: a, keys, linkCounts: COUNTS });
}

type Options = {
  subject?: ReturnType<typeof asset>;
  suggestions?: Suggestion[];
  links?: ReturnType<typeof link>[];
  events?: ReturnType<typeof event>[];
  extra?: MockRoute[];
};

function setup({ subject = asset(), suggestions = [], links = [], events = [], extra = [] }: Options = {}) {
  const id = subject.id;
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(suggestions)) },
    { match: `/api/v1/assets/${id}`, respond: () => detail(subject, [{ kind: "PRIMARY_KEY", name: "invoices_pkey", columns: ["id"], definition: null }]) },
    { match: `/api/v1/assets/${id}/links`, respond: () => jsonResponse(200, { items: links, truncated: false }) },
    { match: `/api/v1/assets/${id}/events`, respond: () => jsonResponse(200, page(events)) },
    { match: `/api/v1/assets/${id}/duplicate-candidates`, respond: { status: 200, body: { items: [] } } },
    { match: `/api/v1/assets/${id}/lineage-checks`, respond: { status: 200, body: { items: [], truncated: false } } },
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page([column({ name: "id", dataType: "bigint", inPrimaryKey: true })])) },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification(), classification({ id: 2, key: "pci", name: "PCI DSS" })] } } },
    { match: "/api/v1/owners", respond: { status: 200, body: { items: OWNERS } } },
    { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(null) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function renderPage(id = 10, queryClient?: QueryClient) {
  return renderWithProviders(
    <Routes>
      <Route path="/assets/:id" element={<AssetPage />} />
    </Routes>,
    { route: `/assets/${id}`, queryClient },
  );
}
const bodyOf = (fetchMock: ReturnType<typeof setup>, method: string, path: string) => {
  const call = fetchMock.mock.calls.find(([url, init]) => String(url) === path && init?.method === method);
  return call ? (JSON.parse(String(call[1]?.body)) as Record<string, unknown>) : undefined;
};

describe("Asset page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("a table shows its breadcrumb, facts, columns, keys and a link to the graph", async () => {
    setup({ subject: asset({ description: "All **invoices**" }) });
    renderPage();
    expect(await screen.findByRole("heading", { level: 2, name: "invoices" })).toBeInTheDocument();
    const crumbs = screen.getByRole("navigation", { name: "Where this asset sits" });
    expect(within(crumbs).getByRole("link", { name: "billing" })).toHaveAttribute("href", "/databases/1");
    expect(within(crumbs).getByRole("link", { name: "public" })).toHaveAttribute("href", "/assets/5");
    expect(screen.getByRole("link", { name: "Show in graph" })).toHaveAttribute("href", "/graph?focusId=10");
    expect(screen.getByRole("link", { name: "Show lineage" })).toHaveAttribute("href", "/lineage?focusId=10");
    expect(screen.getByRole("link", { name: "Where the data ends up" })).toHaveAttribute("href", "/lineage?view=paths&fromId=10&filters=none");
    expect(screen.getByText("invoices", { selector: "strong" })).toBeInTheDocument();
    expect(await screen.findByRole("table", { name: "Columns" })).toBeInTheDocument();
    expect(await screen.findByRole("table", { name: "Keys and indexes" })).toBeInTheDocument();
    expect(screen.getByText("invoices_pkey")).toBeInTheDocument();
  });

  test("a column leads to the lineage of its table with its path lit, a schema to none", async () => {
    setup({ subject: column() });
    const first = renderPage(20);
    expect(await screen.findByRole("link", { name: "Show lineage" })).toHaveAttribute("href", "/lineage?focusId=10&columnId=20");
    expect(screen.getByRole("link", { name: "Where the data ends up" })).toHaveAttribute(
      "href",
      "/lineage?view=paths&level=COLUMN&fromId=20&filters=none",
    );
    first.unmount();
    setup({ subject: asset({ id: 5, kind: "SCHEMA", name: "public", tableType: null }) });
    renderPage(5);
    await screen.findByRole("heading", { level: 2, name: "public" });
    expect(screen.queryByRole("link", { name: "Show lineage" })).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Where the data ends up" })).not.toBeInTheDocument();
  });

  test("on the asset's own page an inherited classification is reached with the keyboard and described by why it is outlined", async () => {
    const user = userEvent.setup();
    setup({ subject: asset({ inheritedClassifications: [classificationRef({ id: 2, key: "pci", name: "PCI DSS", color: "red" })] }) });
    renderPage();
    const badge = (await screen.findByText("PCI DSS")).closest<HTMLElement>(".mantine-Badge-root")!;
    expect(badge).toHaveAttribute("tabindex", "0");
    expect(badge).toHaveAccessibleDescription("Inherited from a level above");
    badge.focus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent("Inherited from a level above");
    await user.keyboard("{Escape}");
  });

  test("what is suggested is in a card of its own and nowhere else: not in the metadata, its badges, the links or the columns", async () => {
    const waiting = [
      suggestion({ id: 1, asset: ref({ id: 20, kind: "COLUMN", name: "email", path: "billing.public.invoices.email", tableId: 10 }), text: "Suggested words about the email." }),
      suggestion({ id: 2, kind: "CLASSIFICATION", action: "ADD", text: null, classification: classificationRef({ name: "Suggested mark" }), asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }) }),
      suggestion({ id: 3, kind: "LINK", action: "ADD", linkKind: "REFERENCES", text: "Suggested note", asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }), target: ref({ id: 11, kind: "TABLE", name: "customers", path: "billing.public.customers", tableId: null }) }),
    ];
    setup({ subject: asset({ description: "Confirmed words" }), suggestions: waiting });
    renderPage();
    const card = (await screen.findByRole("heading", { level: 3, name: "Suggestions" })).closest(".mantine-Paper-root") as HTMLElement;
    expect(within(card).getByText("Suggested mark")).toBeInTheDocument();
    expect(within(card).getByText("Suggested note")).toBeInTheDocument();
    const metadata = screen.getByRole("heading", { level: 3, name: "Metadata" }).closest(".mantine-Paper-root") as HTMLElement;
    expect(within(metadata).getByText("Confirmed words")).toBeInTheDocument();
    expect(within(metadata).getByText("Not classified.")).toBeInTheDocument();
    expect(within(metadata).queryByText(/Suggested/)).not.toBeInTheDocument();
    const links = screen.getByRole("heading", { level: 3, name: "Relationships" }).closest(".mantine-Paper-root") as HTMLElement;
    expect(within(links).queryByText(/Suggested|customers/)).not.toBeInTheDocument();
    // The title of the card is the only place on the page, outside the card, that mentions a suggestion that is waiting.
    const outside = screen.getAllByText(/Suggested (words|mark|note)/).filter((node) => !card.contains(node));
    expect(outside).toHaveLength(0);
  });

  test("a table with suggestions for its columns says how many, beneath its own card", async () => {
    const own = suggestion({ id: 1, asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }) });
    setup({
      extra: [
        {
          match: /^\/api\/v1\/suggestions\?/,
          respond: (url) => (url.includes("assetId=") ? jsonResponse(200, page([own])) : jsonResponse(200, { items: [], page: 1, pageSize: 1, total: 4 })),
        },
      ],
    });
    renderPage();
    await screen.findByRole("heading", { level: 3, name: "Suggestions" });
    const note = await screen.findByRole("note");
    expect(note).toHaveTextContent("3 suggestions are waiting for the columns of this table.");
    expect(within(note).getByRole("link", { name: "Review" })).toHaveAttribute("href", "/suggestions?tableId=10");
  });

  test("a deleted asset, one that is gone from its database, and a failing suggestions request leave the page without noise", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/assets/10", respond: { status: 404, body: { title: "Not found" } } }]));
    const deleted = renderPage();
    expect(await screen.findByText(/does not exist/)).toBeInTheDocument();
    deleted.unmount();

    const removed = setup({ subject: asset({ state: "REMOVED" }), suggestions: [suggestion()] });
    const gone = renderPage();
    expect(await screen.findByText("Gone from the database")).toBeInTheDocument();
    expect(screen.queryByRole("heading", { level: 3, name: "Suggestions" })).not.toBeInTheDocument();
    expect(removed.mock.calls.some(([url]) => String(url).startsWith("/api/v1/suggestions"))).toBe(false);
    gone.unmount();

    setup({ extra: [{ match: "/api/v1/suggestions", respond: { status: 500, body: { title: "Boom" } } }] });
    renderPage();
    expect(await screen.findByRole("table", { name: "Columns" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { level: 3, name: "Suggestions" })).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a hand edit of the metadata judges the suggestions again: the card's request is made once more, under the assets key", async () => {
    const user = userEvent.setup();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const fetchMock = setup({
      subject: asset({ revision: 7, description: "old" }),
      suggestions: [suggestion({ id: 1, asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }) })],
      extra: [{ method: "PUT", match: "/api/v1/assets/10/metadata", respond: new Response(null, { status: 204 }) }],
    });
    renderWithProviders(
      <Routes>
        <Route path="/assets/:id" element={<AssetPage />} />
      </Routes>,
      { route: "/assets/10", queryClient },
    );
    await screen.findByRole("heading", { level: 3, name: "Suggestions" });
    expect(queryClient.getQueryCache().find({ queryKey: ["assets", "suggestions", 10] })).toBeDefined();
    const cards = () => fetchMock.mock.calls.filter(([url]) => String(url).startsWith("/api/v1/suggestions?") && String(url).includes("assetId=10")).length;
    const before = cards();
    await user.click(screen.getByRole("button", { name: "Edit" }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(cards()).toBeGreaterThan(before));
  });

  test("after a decision the asset, its links and its history are read again", async () => {
    const user = userEvent.setup();
    let waiting = [suggestion({ id: 1, asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }) })];
    const fetchMock = setup({
      suggestions: waiting,
      extra: [
        { method: "POST", match: "/api/v1/suggestions/approve", respond: () => {
          waiting = [];
          return jsonResponse(200, { decided: 1, changed: 1, skipped: [] });
        } },
        { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(waiting)) },
      ],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: /^Approve: Set the description/ }));
    await screen.findByRole("group", { name: "What the decision did" });
    const count = (suffix: string) => fetchMock.mock.calls.filter(([url]) => String(url).startsWith(`/api/v1/assets/10${suffix}`)).length;
    await waitFor(() => {
      expect(count("/links")).toBeGreaterThan(1);
      expect(count("/events")).toBeGreaterThan(1);
      expect(count("")).toBeGreaterThan(count("/links") - 1);
    });
  });

  test("an asset that does not exist says so", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/assets/10", respond: { status: 404, body: { title: "Not found" } } }]));
    renderPage();
    expect(await screen.findByText(/does not exist/)).toBeInTheDocument();
  });

  test("a removed asset reads as such", async () => {
    setup({ subject: asset({ state: "REMOVED" }) });
    renderPage();
    expect(await screen.findByText("Gone from the database")).toBeInTheDocument();
  });

  test("edit mode saves the fields with the revision it read, and leaves edit mode", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      subject: asset({ revision: 7, classifications: [classificationRef()], description: "old" }),
      extra: [{ method: "PUT", match: "/api/v1/assets/10/metadata", respond: new Response(null, { status: 204 }) }],
    });
    renderPage();
    await screen.findByText("old");
    await user.click(screen.getByRole("button", { name: "Edit" }));
    const description = screen.getByRole("textbox", { name: "Description" });
    await user.clear(description);
    await user.type(description, "new text");
    await user.click(screen.getByRole("combobox", { name: "Data origin" }));
    await user.click(await screen.findByRole("option", { name: "File import" }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toBeDefined());
    expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toEqual({
      description: "new text",
      origin: "FILE_IMPORT",
      originNote: null,
      classificationIds: [1],
      revision: 7,
      ownerId: null,
    });
    await waitFor(() => expect(screen.queryByRole("button", { name: "Save" })).not.toBeInTheDocument());
  });

  test("cancel leaves edit mode without saving", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.getByRole("button", { name: "Edit" })).toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([, init]) => init?.method === "PUT")).toBe(false);
  });

  test("a 409 offers to load the latest version and keeps what was typed", async () => {
    const user = userEvent.setup();
    let latest = asset({ revision: 7, description: "old" });
    const putBodies: Array<{ revision: number; description: string }> = [];
    const fetchMock = setup({
      subject: latest,
      extra: [
        {
          method: "PUT",
          match: "/api/v1/assets/10/metadata",
          respond: (_url, init) => {
            const body = JSON.parse(String(init?.body)) as { revision: number; description: string };
            putBodies.push(body);
            return body.revision === 7 ? jsonResponse(409, { title: "Conflict" }) : new Response(null, { status: 204 });
          },
        },
        { match: "/api/v1/assets/10", respond: () => detail(latest) },
      ],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    const description = screen.getByRole("textbox", { name: "Description" });
    await user.clear(description);
    await user.type(description, "mine");
    latest = asset({ revision: 8, description: "theirs" });
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText("Somebody saved this asset while you were editing it.")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Load the latest version" }));
    expect(await screen.findByText("Latest version loaded")).toBeInTheDocument();
    expect(screen.getByText("theirs")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Description" })).toHaveValue("mine");

    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(putBodies).toHaveLength(2));
    expect(putBodies[1]).toMatchObject({ revision: 8, description: "mine" });
    expect(fetchMock).toHaveBeenCalled();
  });

  test("after a 409 the fields that were not typed take the other person's version, and a field both changed keeps what was typed", async () => {
    const user = userEvent.setup();
    let latest = asset({ revision: 7, description: "old" });
    const bodies: Array<Record<string, unknown>> = [];
    setup({
      subject: latest,
      extra: [
        {
          method: "PUT",
          match: "/api/v1/assets/10/metadata",
          respond: (_url, init) => {
            const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
            bodies.push(body);
            return body.revision === 7 ? jsonResponse(409, { title: "Conflict" }) : new Response(null, { status: 204 });
          },
        },
        { match: "/api/v1/assets/10", respond: () => detail(latest) },
      ],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    await user.clear(screen.getByRole("textbox", { name: "Description" }));
    await user.type(screen.getByRole("textbox", { name: "Description" }), "mine");
    latest = asset({ revision: 8, description: "theirs", owner: ownerRef({ id: 4, name: "Retail tribe" }), classifications: [classificationRef({ id: 2, key: "pci", name: "PCI DSS" })] });
    await user.click(screen.getByRole("button", { name: "Save" }));
    await user.click(await screen.findByRole("button", { name: "Load the latest version" }));
    await screen.findByText("Latest version loaded");
    expect(screen.getByRole("combobox", { name: "Owner" })).toHaveValue("Retail tribe");

    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodies).toHaveLength(2));
    expect(bodies[1]).toMatchObject({ revision: 8, description: "mine", ownerId: 4, classificationIds: [2] });
  });

  test("links are grouped by how they read from this asset; those from the database cannot be edited", async () => {
    setup({
      links: [
        link({ id: 1 }),
        link({
          id: 2,
          source: ref({ id: 12, kind: "TABLE", name: "payments", path: "billing.public.payments", tableId: null }),
          target: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }),
          provenance: "DATABASE",
          constraintName: "payments_invoice_fk",
        }),
        link({
          id: 3,
          kind: "DERIVED_FROM",
          transformation: "AGGREGATED",
          note: "Monthly roll-up",
          source: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }),
          target: ref({ id: 13, kind: "TABLE", name: "raw", path: "billing.raw.events", tableId: null }),
        }),
        link({
          id: 4,
          kind: "DERIVED_FROM",
          transformation: "COPY",
          source: ref({ id: 14, name: "total", path: "billing.public.invoices.total", tableId: 10 }),
          target: ref({ id: 15, name: "amount", path: "billing.raw.events.amount", tableId: 13 }),
          provenance: "DATABASE",
        }),
      ],
    });
    renderPage();
    const card = (await screen.findByRole("heading", { name: "Relationships" })).closest("div[class*=Paper]") as HTMLElement;
    expect(await within(card).findByText("References")).toBeInTheDocument();
    expect(within(card).getByText("Referenced by")).toBeInTheDocument();
    expect(within(card).getByText("Derives from")).toBeInTheDocument();
    expect(within(card).getByRole("link", { name: "billing.public.customers" })).toHaveAttribute("href", "/assets/11");
    expect(within(card).getByText("Aggregated")).toBeInTheDocument();
    expect(within(card).getByText("Monthly roll-up")).toBeInTheDocument();
    expect(within(card).getByText("Constraint payments_invoice_fk")).toBeInTheDocument();
    expect(within(card).getByText("total →")).toBeInTheDocument();
    expect(within(card).getByText("Links read from the database cannot be edited here.")).toBeInTheDocument();
    expect(within(card).getByRole("button", { name: "Operations for billing.public.customers" })).toBeInTheDocument();
    expect(within(card).queryByRole("button", { name: "Operations for billing.public.payments" })).not.toBeInTheDocument();
  });

  test("a link entered by a person can be deleted after confirming", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      links: [link({ id: 1 })],
      extra: [{ method: "DELETE", match: "/api/v1/links/1", respond: new Response(null, { status: 204 }) }],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for billing.public.customers" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/billing.public.invoices and billing.public.customers/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(fetchMock.mock.calls.some(([url, init]) => String(url) === "/api/v1/links/1" && init?.method === "DELETE")).toBe(true));
  });

  test("the Toadie card is on the page only where the deployment gives the address of Toadie", async () => {
    setup();
    const first = renderPage();
    expect(await screen.findByRole("heading", { level: 2, name: "invoices" })).toBeInTheDocument();
    await screen.findByRole("heading", { level: 3, name: "Relationships" });
    expect(screen.queryByRole("heading", { level: 3, name: "Toadie" })).not.toBeInTheDocument();
    first.unmount();

    setup({
      extra: [
        { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings("https://toadie.example.test") } },
        { match: "/api/v1/assets/10/toadie-references", respond: { status: 200, body: { items: [toadieReference()] } } },
      ],
    });
    renderPage();
    expect(await screen.findByRole("heading", { level: 3, name: "Toadie" })).toBeInTheDocument();
    expect(await screen.findByRole("link", { name: "Open dataset / invoices in Toadie (Same as)" })).toHaveAttribute(
      "href",
      "https://toadie.example.test/entities/dataset/invoices",
    );
  });

  test("adding a link sends its kind, direction and the other asset", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      extra: [
        { method: "POST", match: "/api/v1/links", respond: { status: 201, body: link({ id: 5 }) } },
        {
          match: /\/api\/v1\/assets\?.*kind=TABLE.*q=cust/,
          respond: { status: 200, body: page([asset({ id: 11, name: "customers", path: "billing.public.customers" })]) },
        },
      ],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Add a link" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("combobox", { name: "This asset" }));
    await user.click(await screen.findByRole("option", { name: "Feeds" }));
    await user.click(within(dialog).getByRole("combobox", { name: /Other asset/ }));
    await user.type(within(dialog).getByRole("combobox", { name: /Other asset/ }), "cust");
    await user.click(await screen.findByRole("option", { name: "billing.public.customers" }, { timeout: 2000 }));
    await user.click(within(dialog).getByRole("combobox", { name: "What happens to the data" }));
    await user.click(await screen.findByRole("option", { name: "Transformed" }));
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "POST", "/api/v1/links")).toBeDefined());
    expect(bodyOf(fetchMock, "POST", "/api/v1/links")).toEqual({
      kind: "DERIVED_FROM",
      sourceId: 11,
      targetId: 10,
      transformation: "TRANSFORMED",
      note: null,
    });
  });

  test("a column lists possible duplicates and marks one", async () => {
    const user = userEvent.setup();
    const subject = column({ id: 20 });
    const fetchMock = setup({
      subject,
      extra: [
        {
          match: "/api/v1/assets/20/duplicate-candidates",
          respond: {
            status: 200,
            body: { items: [column({ id: 31, path: "billing.public.customers.email", tableName: "customers" })] },
          },
        },
        { method: "POST", match: "/api/v1/links", respond: { status: 201, body: link({ id: 6, kind: "DUPLICATES" }) } },
      ],
    });
    renderPage(20);
    await user.click(await screen.findByRole("button", { name: "Mark as duplicate: billing.public.customers.email" }));
    await waitFor(() => expect(bodyOf(fetchMock, "POST", "/api/v1/links")).toBeDefined());
    expect(bodyOf(fetchMock, "POST", "/api/v1/links")).toEqual({ kind: "DUPLICATES", sourceId: 20, targetId: 31 });
  });

  test("a duplicate that is already linked shows the conflict", async () => {
    const user = userEvent.setup();
    setup({
      subject: column({ id: 20 }),
      extra: [
        {
          match: "/api/v1/assets/20/duplicate-candidates",
          respond: { status: 200, body: { items: [column({ id: 31, path: "billing.public.customers.email" })] } },
        },
        { method: "POST", match: "/api/v1/links", respond: { status: 409, body: { title: "Conflict" } } },
      ],
    });
    renderPage(20);
    await user.click(await screen.findByRole("button", { name: /^Mark as duplicate: / }));
    expect(await screen.findByText(/already linked this way/)).toBeInTheDocument();
  });

  test("history names foreign keys and view sources, and a rename across schemas reads schema.table", async () => {
    setup({
      events: [
        event({
          id: 1,
          type: "STRUCTURE_CHANGED",
          params: {
            changed: "keys,references,derivedFrom",
            "keys.added": "orders_pkey",
            "references.added": "orders_customer_fk",
            "references.removed": "orders_old_fk",
            "derivedFrom.added": "public.orders, public.customers",
          },
        }),
        event({ id: 2, type: "RENAMED", params: { "name.from": "public.bills", "name.to": "archive.invoices" } }),
      ],
    });
    renderPage();
    expect(await screen.findByText("Structure changed: Keys, Foreign keys, Reads from")).toBeInTheDocument();
    expect(screen.getByText("Keys: added orders_pkey")).toBeInTheDocument();
    expect(screen.getByText("Foreign keys: added orders_customer_fk, removed orders_old_fk")).toBeInTheDocument();
    expect(screen.getByText("Reads from: added public.orders, public.customers")).toBeInTheDocument();
    expect(screen.getByText("Renamed from public.bills to archive.invoices")).toBeInTheDocument();
  });

  describe("unsaved edits", () => {
    const beforeUnload = () => {
      const event = new Event("beforeunload", { cancelable: true });
      window.dispatchEvent(event);
      return event.defaultPrevented;
    };

    test("a reload or a closed tab is held while the typed values differ from what was read, and only then", async () => {
      const user = userEvent.setup();
      setup({ subject: asset({ description: "old" }) });
      renderPage();
      await screen.findByText("old");
      expect(beforeUnload()).toBe(false);

      await user.click(screen.getByRole("button", { name: "Edit" }));
      expect(beforeUnload()).toBe(false);
      await user.type(screen.getByRole("textbox", { name: "Description" }), "!");
      expect(beforeUnload()).toBe(true);

      await user.type(screen.getByRole("textbox", { name: "Description" }), "{Backspace}");
      expect(beforeUnload()).toBe(false);

      await user.type(screen.getByRole("textbox", { name: "Description" }), "?");
      expect(beforeUnload()).toBe(true);
      await user.click(screen.getByRole("button", { name: "Cancel" }));
      expect(beforeUnload()).toBe(false);
    });

    test("after a save nothing is held", async () => {
      const user = userEvent.setup();
      setup({
        subject: asset({ description: "old" }),
        extra: [{ method: "PUT", match: "/api/v1/assets/10/metadata", respond: new Response(null, { status: 204 }) }],
      });
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Edit" }));
      await user.type(screen.getByRole("textbox", { name: "Description" }), "!");
      expect(beforeUnload()).toBe(true);
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(screen.queryByRole("button", { name: "Save" })).not.toBeInTheDocument());
      expect(beforeUnload()).toBe(false);
    });
  });

  describe("the classification picker", () => {
    test("is disabled with a loading state until the registry is there, and names the asset's own classifications meanwhile", async () => {
      const user = userEvent.setup();
      const pending: Array<(response: Response) => void> = [];
      setup({
        subject: asset({ classifications: [classificationRef()] }),
        extra: [{ match: "/api/v1/classifications", respond: () => new Promise<Response>((resolve) => pending.push(resolve)) }],
      });
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Edit" }));
      const picker = screen.getByRole("combobox", { name: "Classifications" });
      expect(picker).toBeDisabled();
      expect(screen.getByRole("status", { name: "Loading…" })).toBeInTheDocument();
      expect(screen.getByText("GDPR", { selector: ".mantine-MultiSelect-pill span, .mantine-Pill-label" })).toBeInTheDocument();

      pending.forEach((resolve) => resolve(jsonResponse(200, { items: [classification()] })));
      await waitFor(() => expect(screen.getByRole("combobox", { name: "Classifications" })).toBeEnabled());
      expect(screen.queryByRole("status", { name: "Loading…" })).not.toBeInTheDocument();
    });

    test("stays disabled and shows the error when the registry cannot be loaded", async () => {
      const user = userEvent.setup();
      setup({
        subject: asset({ classifications: [classificationRef()] }),
        extra: [{ match: "/api/v1/classifications", respond: { status: 500, body: { title: "Boom", status: 500 } } }],
      });
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Edit" }));
      expect(await screen.findByText("The classifications could not be loaded")).toBeInTheDocument();
      expect(screen.getByText("Load failed (500)")).toBeInTheDocument();
      expect(screen.getByRole("combobox", { name: "Classifications" })).toBeDisabled();
      expect(screen.queryByRole("status", { name: "Loading…" })).not.toBeInTheDocument();
    });
  });

  describe("the children of an asset", () => {
    const childRequests = (fetchMock: ReturnType<typeof setup>) =>
      fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x")).filter((url) => url.pathname === "/api/v1/assets" && url.searchParams.has("parentId"));

    test("an asset gone from its database lists its removed children, which read as removed", async () => {
      const fetchMock = setup({
        subject: asset({ state: "REMOVED" }),
        extra: [
          {
            match: "/api/v1/assets",
            respond: (url) =>
              jsonResponse(200, page(new URL(url, "http://x").searchParams.get("state") === "REMOVED" ? [column({ id: 21, name: "email", state: "REMOVED" })] : [])),
          },
        ],
      });
      renderPage();
      const row = (await screen.findByRole("link", { name: "email" })).closest("tr")!;
      expect(within(row).getByText("Gone from the database")).toBeInTheDocument();
      expect(childRequests(fetchMock).every((url) => url.searchParams.get("state") === "REMOVED")).toBe(true);
    });

    test("an active asset asks for the default (active) children", async () => {
      const fetchMock = setup();
      renderPage();
      await screen.findByRole("table", { name: "Columns" });
      expect(childRequests(fetchMock).length).toBeGreaterThan(0);
      expect(childRequests(fetchMock).every((url) => !url.searchParams.has("state"))).toBe(true);
    });
  });

  test("the operations of two links whose other ends share a name are told apart by the path", async () => {
    setup({
      links: [
        link({ id: 1, target: ref({ id: 11, kind: "COLUMN", name: "id", path: "billing.public.customers.id", tableId: 5 }) }),
        link({ id: 2, target: ref({ id: 12, kind: "COLUMN", name: "id", path: "billing.public.payments.id", tableId: 6 }) }),
      ],
    });
    renderPage();
    expect(await screen.findByRole("button", { name: "Operations for billing.public.customers.id" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Operations for billing.public.payments.id" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Operations for id" })).not.toBeInTheDocument();
  });

  test("history is rendered as sentences in the viewer's language", async () => {
    setup({
      events: [
        event({ id: 1, type: "RENAMED", params: { "name.from": "bills", "name.to": "invoices" } }),
        event({
          id: 2,
          type: "METADATA_CHANGED",
          params: { changed: "origin,classifications,description", "origin.from": "", "origin.to": "FILE_IMPORT", "classifications.added": "gdpr" },
        }),
        event({
          id: 3,
          type: "LINK_ADDED",
          byAgent: true,
          params: { kind: "REFERENCES", direction: "OUT", other: "billing.public.customers", otherId: "11" },
        }),
        event({ id: 4, type: "REMOVED" }),
      ],
    });
    renderPage();
    expect(await screen.findByText("Renamed from bills to invoices")).toBeInTheDocument();
    expect(screen.getByText("Metadata changed: Data origin, Classifications, Description")).toBeInTheDocument();
    expect(screen.getByText("Data origin: File import")).toBeInTheDocument();
    expect(screen.getByText("Classifications: added gdpr")).toBeInTheDocument();
    expect(screen.getByText("Link added (references)")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "billing.public.customers" })).toHaveAttribute("href", "/assets/11");
    expect(screen.getByText(/Alice Admin via an agent/)).toBeInTheDocument();
    expect(screen.getByText("Gone from the database", { selector: ".mantine-Timeline-itemTitle" })).toBeInTheDocument();
  });
});

describe("Asset page: the results to check of a column", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("a column's page asks what is to check at both ends of its flows, and a table's for neither", async () => {
    const reads = (fetchMock: ReturnType<typeof setup>) =>
      fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.includes("/lineage-checks"));
    const onTable = setup();
    const first = renderPage();
    expect(await screen.findByRole("table", { name: "Columns" })).toBeInTheDocument();
    expect(reads(onTable)).toHaveLength(0);
    first.unmount();
    const onColumn = setup({ subject: column() });
    renderPage(20);
    await waitFor(() =>
      expect(reads(onColumn).sort()).toEqual(["/api/v1/assets/20/lineage-checks?as=RESULT", "/api/v1/assets/20/lineage-checks?as=SOURCE"]),
    );
  });
});

describe("Asset page: a busy database", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("a busy database is named, keeps what was typed and is no conflict to load anything for", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      extra: [
        {
          method: "PUT",
          match: "/api/v1/assets/10/metadata",
          respond: () => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] }),
        },
      ],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    const description = screen.getByRole("textbox", { name: "Description" });
    await user.clear(description);
    await user.type(description, "mine");
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(
      await screen.findByText("The database “billing” is being imported or changed, so this request changed nothing. Try again shortly."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Somebody saved this asset while you were editing it.")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Load the latest version" })).not.toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Description" })).toHaveValue("mine");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(fetchMock.mock.calls.filter(([, init]) => init?.method === "PUT")).toHaveLength(2));
  });
});

describe("Asset page: the owner", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  const metadata = async () => {
    const heading = await screen.findByRole("heading", { level: 3, name: "Metadata" });
    return within(heading.closest(".mantine-Paper-root") as HTMLElement);
  };
  /** The owner that Toadie gives the asset itself: by default Retail tribe, through its team `retail`. */
  const toadieOwner = (team: { identifier: string; title: string } = { identifier: "retail", title: "Retail Tribe of Toadie" }) => ({
    owner: ownerRef({ id: 4, key: "retail", name: "Retail tribe", contact: "#retail" }),
    team,
  });

  test("one that Toadie gives comes before the inherited one and names its team", async () => {
    setup({ subject: asset({ toadieOwner: toadieOwner(), inheritedOwner: inheritedOwner({}, { name: "Platform" }) }) });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Retail tribe")).toBeInTheDocument();
    expect(card.getByText("#retail")).toBeInTheDocument();
    expect(card.getByText("From Toadie: team Retail Tribe of Toadie")).toBeInTheDocument();
    expect(card.queryByText("Platform")).not.toBeInTheDocument();
    expect(card.queryByText(/inherited/i)).not.toBeInTheDocument();
    expect(card.queryByText(/^Toadie says/)).not.toBeInTheDocument();
  });

  test("a team without a title is named by its identifier", async () => {
    setup({ subject: asset({ toadieOwner: toadieOwner({ identifier: "retail-squad", title: "" }) }) });
    renderPage();
    expect((await metadata()).getByText("From Toadie: team retail-squad")).toBeInTheDocument();
  });

  test("one inherited from what Toadie gives above says both", async () => {
    setup({ subject: asset({ inheritedOwner: inheritedOwner({ source: "TOADIE" }) }) });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Payments squad")).toBeInTheDocument();
    expect(card.getByText(/^From Toadie, inherited from schema/)).toBeInTheDocument();
    expect(card.getByRole("link", { name: "billing" })).toHaveAttribute("href", "/assets/5");
  });

  test("one set by hand counts, and where Toadie names another for the same asset it says which", async () => {
    setup({ subject: asset({ owner: ownerRef(), toadieOwner: toadieOwner() }) });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Payments squad")).toBeInTheDocument();
    expect(card.getByText("Toadie says Retail tribe.")).toBeInTheDocument();
    expect(card.queryByText(/^From Toadie/)).not.toBeInTheDocument();
    expect(card.queryByText("#retail")).not.toBeInTheDocument();
  });

  test("where Toadie names the same owner as the one set by hand, nothing more is said", async () => {
    setup({ subject: asset({ owner: ownerRef(), toadieOwner: { owner: ownerRef(), team: { identifier: "payments-squad", title: "Payments Squad" } } }) });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Payments squad")).toBeInTheDocument();
    expect(card.queryByText(/Toadie/)).not.toBeInTheDocument();
  });

  describe("which of the two counts", () => {
    const open = { state: "OPEN" as const, keptAt: null, keptByName: null };
    const kept = { state: "KEPT" as const, keptAt: 1_700_000_000_000, keptByName: "Alice Admin" };
    const asked = () => asset({ owner: ownerRef(), toadieOwner: toadieOwner(), ownerQuestion: open });
    const CHANGED = "The question is no longer as shown. Nothing was changed.";

    /** The page of an asset that is read as `subject` gives it, and what its answers are answered with. */
    function answering(subject: () => ReturnType<typeof asset>, answer: "keep" | "follow", respond: () => Response | Promise<Response>) {
      return setup({
        extra: [
          { match: "/api/v1/assets/10", respond: () => detail(subject()) },
          { method: "POST", match: `/api/v1/assets/10/owner-question/${answer}`, respond },
        ],
      });
    }
    const reads = (fetchMock: ReturnType<typeof setup>, path: string) =>
      fetchMock.mock.calls.filter(([url, init]) => String(url).split("?")[0] === path && (init?.method ?? "GET") === "GET").length;
    const whole = async () => (await metadata()).getByRole("group", { name: "Owner" });

    test("asks nothing where there is no question", async () => {
      setup({ subject: asset({ owner: ownerRef(), toadieOwner: toadieOwner() }) });
      renderPage();
      const card = await metadata();
      expect(card.getByText("Toadie says Retail tribe.")).toBeInTheDocument();
      expect(card.queryByRole("button", { name: /^Keep|^Follow Toadie/ })).not.toBeInTheDocument();
    });

    test("keeping sends the two owners as shown, reads everything again and leaves the way to follow", async () => {
      const user = userEvent.setup();
      const toast = vi.spyOn(notifications, "show");
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      queryClient.setQueryData([...OWNER_QUESTIONS_KEY, "OPEN"], page([]));
      let subject = asked();
      let release = () => {};
      const gate = new Promise<void>((resolve) => {
        release = resolve;
      });
      const fetchMock = answering(() => subject, "keep", async () => {
        await gate;
        subject = asset({ owner: ownerRef(), toadieOwner: toadieOwner(), ownerQuestion: kept });
        return new Response(null, { status: 204 });
      });
      renderPage(10, queryClient);
      const card = await metadata();
      const history = reads(fetchMock, "/api/v1/assets/10/events");

      await user.click(card.getByRole("button", { name: "Keep Payments squad" }));
      expect(card.getByRole("button", { name: "Keep Payments squad" })).toBeDisabled();
      expect(card.getByRole("button", { name: "Follow Toadie" })).toBeDisabled();
      release();

      expect(await card.findByText("Kept by Alice Admin. Asked again when either owner changes.")).toBeInTheDocument();
      expect(bodyOf(fetchMock, "POST", "/api/v1/assets/10/owner-question/keep")).toEqual({ ownerId: 3, toadieOwnerId: 4 });
      expect(card.queryByRole("button", { name: "Keep Payments squad" })).not.toBeInTheDocument();
      await waitFor(() => expect(card.getByRole("button", { name: "Follow Toadie" })).toBeEnabled());
      expect(await whole()).toHaveFocus();
      expect(reads(fetchMock, "/api/v1/assets/10/events")).toBeGreaterThan(history);
      expect(queryClient.getQueryState([...OWNER_QUESTIONS_KEY, "OPEN"])?.isInvalidated).toBe(true);
      expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "Owner kept" }));
      toast.mockRestore();
    });

    test("following, also a kept one, takes the hand-set owner away and nothing is asked", async () => {
      const user = userEvent.setup();
      const toast = vi.spyOn(notifications, "show");
      let subject = asset({ owner: ownerRef(), toadieOwner: toadieOwner(), ownerQuestion: kept });
      const fetchMock = answering(() => subject, "follow", () => {
        subject = asset({ revision: 5, toadieOwner: toadieOwner() });
        return new Response(null, { status: 204 });
      });
      renderPage();
      const card = await metadata();
      expect(card.queryByRole("button", { name: /^Keep/ })).not.toBeInTheDocument();

      await user.click(card.getByRole("button", { name: "Follow Toadie" }));
      expect(await card.findByText("From Toadie: team Retail Tribe of Toadie")).toBeInTheDocument();
      expect(bodyOf(fetchMock, "POST", "/api/v1/assets/10/owner-question/follow")).toEqual({ ownerId: 3, toadieOwnerId: 4 });
      expect(card.queryByRole("button", { name: "Follow Toadie" })).not.toBeInTheDocument();
      expect(card.queryByText(/^Toadie says|^Kept by/)).not.toBeInTheDocument();
      expect(await whole()).toHaveFocus();
      expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "The owner from Toadie now counts" }));
      toast.mockRestore();
    });

    test("a question that is another by now is said, by the type of the refusal, and read again", async () => {
      const user = userEvent.setup();
      let subject = asked();
      answering(() => subject, "follow", () => {
        subject = asset({ owner: ownerRef({ id: 4, key: "retail", name: "Retail tribe" }), toadieOwner: toadieOwner() });
        return jsonResponse(409, { type: "urn:hypatia:owner-question-changed", status: 409, detail: "words that are never shown" });
      });
      renderPage();
      const card = await metadata();

      await user.click(card.getByRole("button", { name: "Follow Toadie" }));
      expect(await card.findByRole("alert")).toHaveTextContent(CHANGED);
      await waitFor(() => expect(card.queryByText(/^Toadie says/)).not.toBeInTheDocument());
      expect(card.queryByRole("button", { name: "Follow Toadie" })).not.toBeInTheDocument();
      expect(await whole()).toHaveFocus();
    });

    /** An answer that is held until it is let go, so that the page can be seen while it is under way. */
    function held(respond: () => Response) {
      let release = () => {};
      const gate = new Promise<void>((resolve) => {
        release = resolve;
      });
      return {
        release: () => release(),
        respond: async () => {
          await gate;
          return respond();
        },
      };
    }

    test("another failure is said as elsewhere, reads nothing again and gives the keyboard back to the button", async () => {
      const user = userEvent.setup();
      const refusal = held(() => jsonResponse(500, { title: "Boom", status: 500 }));
      const fetchMock = answering(asked, "keep", refusal.respond);
      renderPage();
      const card = await metadata();
      const before = reads(fetchMock, "/api/v1/assets/10");
      const keep = card.getByRole("button", { name: "Keep Payments squad" });

      await user.click(keep);
      // A browser takes the keyboard from a button that is turned off. The test's DOM does not, nor can such a button be blurred:
      // the keyboard is put on something else and taken from that.
      const elsewhere = card.getByRole("group", { name: "Owner" });
      elsewhere.focus();
      elsewhere.blur();
      expect(document.body).toHaveFocus();
      refusal.release();

      expect(await card.findByRole("alert")).toHaveTextContent("Save failed (500)");
      expect(card.queryByText(CHANGED)).not.toBeInTheDocument();
      expect(keep).toBeEnabled();
      await waitFor(() => expect(keep).toHaveFocus());
      expect(reads(fetchMock, "/api/v1/assets/10")).toBe(before);
    });

    test("a busy database, a conflict of another type, is named as such and reads nothing again", async () => {
      const user = userEvent.setup();
      const fetchMock = answering(asked, "keep", () =>
        jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] }),
      );
      renderPage();
      const card = await metadata();
      const before = reads(fetchMock, "/api/v1/assets/10");

      await user.click(card.getByRole("button", { name: "Keep Payments squad" }));
      expect(await card.findByRole("alert")).toHaveTextContent(
        "The database “billing” is being imported or changed, so this request changed nothing. Try again shortly.",
      );
      expect(card.queryByText(CHANGED)).not.toBeInTheDocument();
      expect(reads(fetchMock, "/api/v1/assets/10")).toBe(before);
    });

    test("nothing is edited while an answer is under way, and its failure is still said after that", async () => {
      const user = userEvent.setup();
      const refusal = held(() => jsonResponse(500, { title: "Boom", status: 500 }));
      answering(asked, "keep", refusal.respond);
      renderPage();
      const card = await metadata();

      await user.click(card.getByRole("button", { name: "Keep Payments squad" }));
      expect(card.getByRole("button", { name: "Edit" })).toBeDisabled();
      refusal.release();

      expect(await card.findByRole("alert")).toHaveTextContent("Save failed (500)");
      // Editing starts afresh: the failure is not said again, nor the keyboard taken, when the form is left.
      await user.click(card.getByRole("button", { name: "Edit" }));
      await user.click(card.getByRole("button", { name: "Cancel" }));
      expect(card.queryByRole("alert")).not.toBeInTheDocument();
    });

    test("a draft made after following is saved with the revision that following gave", async () => {
      const user = userEvent.setup();
      let subject = asked();
      const following = held(() => {
        subject = asset({ revision: 5, toadieOwner: toadieOwner() });
        return new Response(null, { status: 204 });
      });
      const fetchMock = setup({
        extra: [
          { match: "/api/v1/assets/10", respond: () => detail(subject) },
          { method: "POST", match: "/api/v1/assets/10/owner-question/follow", respond: following.respond },
          { method: "PUT", match: "/api/v1/assets/10/metadata", respond: new Response(null, { status: 204 }) },
        ],
      });
      renderPage();
      const card = await metadata();

      await user.click(card.getByRole("button", { name: "Follow Toadie" }));
      expect(card.getByRole("button", { name: "Edit" })).toBeDisabled();
      following.release();
      await waitFor(() => expect(card.getByRole("button", { name: "Edit" })).toBeEnabled());

      await user.click(card.getByRole("button", { name: "Edit" }));
      await user.type(screen.getByRole("textbox", { name: "Description" }), " more");
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toBeDefined());
      expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toMatchObject({ revision: 5, ownerId: null });
    });
  });

  test("the form says that Toadie's owner will count once the hand-set one is cleared", async () => {
    const user = userEvent.setup();
    setup({ subject: asset({ owner: ownerRef(), toadieOwner: toadieOwner(), inheritedOwner: inheritedOwner({}, { name: "Platform" }) }) });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    const picker = await screen.findByRole("combobox", { name: "Owner" });
    await waitFor(() => expect(picker).toBeEnabled());
    expect(screen.getByText("Left empty, the owner from Toadie applies: Retail tribe.")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Clear the owner" }));
    expect(picker).toHaveAttribute("placeholder", "None of its own (Retail tribe)");
  });

  test("is read again when a reference is removed on the page", async () => {
    const user = userEvent.setup();
    let subject = asset({ toadieOwner: toadieOwner() });
    let references = [toadieReference()];
    setup({
      extra: [
        { match: "/api/v1/assets/10", respond: () => detail(subject) },
        { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings("https://toadie.example.test") } },
        { match: "/api/v1/assets/10/toadie-references", respond: () => jsonResponse(200, { items: references }) },
        {
          method: "DELETE",
          match: "/api/v1/toadie-references/70",
          respond: () => {
            subject = asset();
            references = [];
            return new Response(null, { status: 204 });
          },
        },
      ],
    });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Retail tribe")).toBeInTheDocument();
    await user.click(await screen.findByRole("button", { name: "Operations for dataset / invoices (Same as)" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    expect(await card.findByText("No owner")).toBeInTheDocument();
  });

  test("is read again after a later reading of Toadie", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    let subject = asset();
    let lastSuccessAt = Date.UTC(2026, 11, 29, 10, 0);
    setup({
      extra: [
        { match: "/api/v1/assets/10", respond: () => detail(subject) },
        {
          match: "/api/v1/toadie",
          respond: () => jsonResponse(200, toadieSettings("https://toadie.example.test", { enabled: true, lastSuccessAt })),
        },
        { match: "/api/v1/assets/10/toadie-references", respond: { status: 200, body: { items: [toadieReference()] } } },
      ],
    });
    renderPage();
    const card = await metadata();
    expect(card.getByText("No owner")).toBeInTheDocument();
    await screen.findByRole("group", { name: "State of reading Toadie" });
    subject = asset({ toadieOwner: toadieOwner() });
    lastSuccessAt += 60_000;
    await act(() => vi.advanceTimersByTimeAsync(31_000));
    expect(await card.findByText("Retail tribe")).toBeInTheDocument();
    vi.useRealTimers();
  });

  test("its own is shown with the contact as plain text, and what is above it is not", async () => {
    setup({ subject: asset({ owner: ownerRef({ contact: "payments@example.test" }), inheritedOwner: inheritedOwner({}, { id: 4, name: "Retail tribe" }) }) });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Payments squad")).toBeInTheDocument();
    expect(card.getByText("payments@example.test")).toBeInTheDocument();
    expect(card.queryByRole("link", { name: "payments@example.test" })).not.toBeInTheDocument();
    expect(card.queryByText("Retail tribe")).not.toBeInTheDocument();
    expect(card.queryByText(/Inherited from/)).not.toBeInTheDocument();
  });

  test("an inherited one says where it comes from and links to it", async () => {
    setup({ subject: asset({ inheritedOwner: inheritedOwner() }) });
    renderPage();
    const card = await metadata();
    expect(card.getByText("Payments squad")).toBeInTheDocument();
    expect(card.getByText(/Inherited from schema/)).toBeInTheDocument();
    expect(card.getByRole("link", { name: "billing" })).toHaveAttribute("href", "/assets/5");
  });

  test("without one the card says so", async () => {
    setup();
    renderPage();
    const card = await metadata();
    expect(card.getByText("No owner")).toBeInTheDocument();
  });

  test("a column shows the owner it falls back to and has nothing to edit", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      subject: column({ inheritedOwner: inheritedOwner({ from: { id: 10, kind: "TABLE", name: "invoices" } }) }),
      extra: [{ method: "PUT", match: "/api/v1/assets/20/metadata", respond: new Response(null, { status: 204 }) }],
    });
    renderPage(20);
    expect(await screen.findByText(/Inherited from table/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Edit" }));
    expect(screen.queryByRole("combobox", { name: "Owner" })).not.toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url]) => String(url) === "/api/v1/owners")).toBe(false);
    await user.type(screen.getByRole("textbox", { name: "Description" }), "Words");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/20/metadata")).toBeDefined());
    expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/20/metadata")?.ownerId).toBeNull();
  });

  test("the form names what an asset without an owner of its own falls back to", async () => {
    const user = userEvent.setup();
    setup({ subject: asset({ inheritedOwner: inheritedOwner() }) });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    const picker = await screen.findByRole("combobox", { name: "Owner" });
    expect(picker).toHaveAttribute("placeholder", "None of its own (Payments squad)");
    expect(screen.getByText("Left empty, the inherited owner applies: Payments squad.")).toBeInTheDocument();
  });

  test("picking one is saved with the revision, and it is the only thing that changed", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({ extra: [{ method: "PUT", match: "/api/v1/assets/10/metadata", respond: new Response(null, { status: 204 }) }] });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    await waitFor(() => expect(screen.getByRole("combobox", { name: "Owner" })).toBeEnabled());
    await user.click(screen.getByRole("combobox", { name: "Owner" }));
    await user.click(await screen.findByRole("option", { name: "Retail tribe" }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toBeDefined());
    expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toEqual({
      description: null,
      origin: null,
      originNote: null,
      classificationIds: [],
      revision: 4,
      ownerId: 4,
    });
  });

  test("clearing it sends none, and an untouched form sends the owner it was given", async () => {
    const user = userEvent.setup();
    const fetchMock = setup({
      subject: asset({ owner: ownerRef() }),
      extra: [{ method: "PUT", match: "/api/v1/assets/10/metadata", respond: new Response(null, { status: 204 }) }],
    });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    expect(screen.getByRole("combobox", { name: "Owner" })).toHaveValue("Payments squad");
    await user.type(screen.getByRole("textbox", { name: "Description" }), "Words");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")).toBeDefined());
    expect(bodyOf(fetchMock, "PUT", "/api/v1/assets/10/metadata")?.ownerId).toBe(3);

    await user.click(await screen.findByRole("button", { name: "Edit" }));
    await user.click(screen.getByRole("button", { name: "Clear the owner" }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(fetchMock.mock.calls.filter(([, init]) => init?.method === "PUT")).toHaveLength(2));
    const puts = fetchMock.mock.calls.filter(([, init]) => init?.method === "PUT");
    expect(JSON.parse(String(puts[1][1]?.body)).ownerId).toBeNull();
  });

  test("Enter on the focused field keeps the owner, and the clear button is a button with a name that the keyboard reaches", async () => {
    const user = userEvent.setup();
    setup({ subject: asset({ owner: ownerRef() }) });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    const picker = screen.getByRole("combobox", { name: "Owner" });
    await waitFor(() => expect(picker).toBeEnabled());
    await user.click(picker);
    await user.keyboard("{Enter}");
    expect(screen.getByRole("combobox", { name: "Owner" })).toHaveValue("Payments squad");

    const clear = screen.getByRole("button", { name: "Clear the owner" });
    expect(clear).toHaveAttribute("tabindex", "0");
    clear.focus();
    await user.keyboard("{Enter}");
    expect(screen.getByRole("combobox", { name: "Owner" })).toHaveValue("");
    expect(screen.getByRole("combobox", { name: "Owner" })).toHaveFocus();
  });

  test("the data origin can be cleared with a named button too, and Enter on it keeps the value", async () => {
    const user = userEvent.setup();
    setup({ subject: asset({ origin: "API_IMPORT" }) });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    await user.click(screen.getByRole("combobox", { name: "Data origin" }));
    await user.keyboard("{Enter}");
    expect(screen.getByRole("combobox", { name: "Data origin" })).toHaveValue("Import via API");
    await user.click(screen.getByRole("button", { name: "Clear the data origin" }));
    expect(screen.getByRole("combobox", { name: "Data origin" })).toHaveFocus();
    expect(screen.getByRole("combobox", { name: "Data origin" })).toHaveValue("");
  });

  test("the picker stays disabled and shows the error when the list cannot be loaded", async () => {
    const user = userEvent.setup();
    setup({ extra: [{ match: "/api/v1/owners", respond: { status: 500, body: { title: "Boom", status: 500 } } }] });
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit" }));
    expect(await screen.findByText("The owners could not be loaded")).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "Owner" })).toBeDisabled();
  });
});
