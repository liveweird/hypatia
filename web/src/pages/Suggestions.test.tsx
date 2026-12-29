import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import Suggestions from "./Suggestions";
import { ownerRef, page, ref } from "../test/assetFixtures";
import { classificationRef, database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";

const orders = ref({ id: 12, kind: "TABLE", name: "orders", path: "billing.public.orders", tableId: null });
const email = suggestion();
const phone = suggestion({
  id: 2,
  asset: ref({ id: 31, name: "phone", path: "billing.public.customers.phone", tableId: 11 }),
  suggestedPath: "billing.public.customers.phone",
  kind: "ORIGIN",
  origin: "API_IMPORT",
  text: null,
  current: { text: null, origin: "MANUAL_INPUT", owner: null, transformation: null, toadieOwner: null },
  condition: "CHANGED_SINCE",
});
const total = suggestion({
  id: 3,
  asset: ref({ id: 41, name: "total", path: "billing.public.orders.total", tableId: 12 }),
  table: orders,
  suggestedPath: "billing.public.orders.total",
  kind: "CLASSIFICATION",
  action: "ADD",
  text: null,
  classification: classificationRef(),
});

function setup(items = [email, phone, total], extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(items)) },
    { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const listCalls = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/suggestions?"));
const lastCall = (fetchMock: ReturnType<typeof setup>) => new URL(listCalls(fetchMock).at(-1) ?? "", "http://x").searchParams;

describe("Suggestions page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a row that adds a reference to Toadie and one that removes it are named apart", async () => {
    const shared = { asset: orders, suggestedPath: orders.path };
    setup([
      referenceSuggestion({ ...shared, id: 4 }),
      referenceSuggestion({ ...shared, id: 5, action: "REMOVE", reference: suggestedReference({ referenceId: 9 }) }),
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });

    expect(await screen.findByRole("row", { name: /^Add a Toadie reference: orders, key profiler/ })).toBeInTheDocument();
    expect(screen.getByRole("row", { name: /^Remove a Toadie reference: orders, key profiler/ })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Approve: Add a Toadie reference, orders" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Approve: Remove a Toadie reference, orders" })).toBeInTheDocument();
  });

  test("asks for what waits, ordered by place, and says where suggestions come from in the words of the scopes", async () => {
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const params = lastCall(fetchMock);
    expect(params.get("status")).toBe("PENDING");
    expect(params.get("sort")).toBe("path");
    expect(params.get("page")).toBe("1");
    expect(screen.getByRole("heading", { level: 2, name: "Suggestions" })).toBeInTheDocument();
    const help = screen.getByText(/What agents propose/);
    expect(help).toHaveTextContent("“Write, with approval”");
    expect(help).toHaveTextContent("a “Write, without approval” key changes the catalog at once and never appears here");
    expect(help).toHaveTextContent("a “Read” key cannot change anything");
    // Two sentences at most, and the one about the column belongs to the column.
    expect(help.textContent?.match(/[.!?](\s|$)/g)).toHaveLength(2);
    expect(help).not.toHaveTextContent("First suggested");
    expect(screen.getByRole("button", { name: /^First suggested/ })).toHaveAccessibleDescription(
      "When an agent first suggested this. A suggestion that the agent corrects later keeps this date.",
    );
  });

  test("a row says what is suggested, on what, what is there now, by which key and since when", async () => {
    setup([suggestion({ current: { text: "Old words", origin: null, owner: null, transformation: null, toadieOwner: null } })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByText("The address invoices are sent to.")).closest("tr")!;
    expect(within(row).getByRole("link", { name: "email" })).toHaveAttribute("href", "/assets/30");
    expect(within(row).getByText("Set the description")).toBeInTheDocument();
    expect(within(row).getByText("Old words")).toBeInTheDocument();
    expect(within(row).getByRole("button", { name: "Only suggestions of profiler" })).toHaveTextContent("profiler");
    expect(within(row).getByText("3 days ago")).toBeInTheDocument();
    expect(within(row).getByText("Ready")).toBeInTheDocument();
  });

  test("rows of one table sit under one header naming it, in the order they came", async () => {
    setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const table = screen.getByRole("table", { name: "Suggestions" });
    const rows = within(table).getAllByRole("row").slice(1);
    // customers header, email, phone, then orders header, total
    expect(rows).toHaveLength(5);
    expect(within(rows[0]).getByRole("link", { name: "customers" })).toHaveAttribute("href", "/assets/11");
    expect(within(rows[0]).getByText("billing / public")).toBeInTheDocument();
    expect(within(rows[1]).getByRole("link", { name: "email" })).toBeInTheDocument();
    expect(within(rows[2]).getByRole("link", { name: "phone" })).toBeInTheDocument();
    expect(within(rows[3]).getByRole("link", { name: "orders" })).toBeInTheDocument();
    expect(within(rows[4]).getByRole("link", { name: "total" })).toBeInTheDocument();
  });

  test("sorted by time, there are no headers and every row says where it is", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /^First suggested/ }));
    await waitFor(() => expect(lastCall(fetchMock).get("sort")).toBe("createdAt"));
    await waitFor(() => expect(screen.getAllByRole("row")).toHaveLength(4));
    const row = screen.getByText("The address invoices are sent to.").closest("tr")!;
    expect(within(row).getByText("billing / public / customers")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /^First suggested/ }));
    await waitFor(() => expect(lastCall(fetchMock).get("sort")).toBe("-createdAt"));
  });

  test("a condition is said in words, with its explanation for those who cannot hover", async () => {
    setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByText("API_IMPORT", { exact: false }).catch(() => screen.findByText("Import via API"))).closest("tr")!;
    const badge = within(row).getByText("Changed since").closest<HTMLElement>(".mantine-Badge-root")!;
    // Reached with the keyboard, described when reached: the words are not part of the row a screen reader reads through.
    expect(badge).toHaveAttribute("tabindex", "0");
    expect(badge).toHaveAccessibleDescription(/Somebody changed this after the agent made its suggestion/);
    expect(within(row).getByText(/Somebody changed this after the agent made its suggestion/)).toHaveAttribute("hidden");
    expect(within(row).getByText("Manual input")).toBeInTheDocument();
  });

  test("an earlier rejection of the same content is shown on the row with its reason and who said it", async () => {
    setup([
      suggestion({
        condition: "REJECTED_BEFORE",
        earlierRejection: { reason: "Not what the column holds", rejectedAt: Date.now() - 2 * 24 * 60 * 60 * 1000, rejectedByName: "Alice Admin" },
      }),
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByText("Rejected before", { selector: "span" })).closest("tr")!;
    expect(within(row).getByText(/Rejected before: Alice Admin,/)).toBeInTheDocument();
    expect(within(row).getByText("2 days ago")).toBeInTheDocument();
    // The reason reads as the reason of a decided row does, and the line about it is one colour.
    expect(within(row).getByText("Reason:")).toBeInTheDocument();
    expect(within(row).getByText("Not what the column holds")).toBeInTheDocument();
    const line = within(row).getByText(/Rejected before: Alice Admin,/);
    expect(line.getAttribute("style") ?? "").not.toContain("dimmed");
    expect(within(row).getByText("2 days ago").getAttribute("style") ?? "").not.toContain("dimmed");
  });

  test("an earlier rejection without a reason says so in the words of a decided row", async () => {
    setup([suggestion({ condition: "REJECTED_BEFORE", earlierRejection: { reason: null, rejectedAt: Date.now() - 60_000, rejectedByName: "Alice Admin" } })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByText(/Rejected before: Alice Admin,/)).closest("tr")!;
    expect(within(row).getByText("No reason given")).toBeInTheDocument();
  });

  test("a row of a revoked key says so", async () => {
    setup([suggestion({ client: { id: 8, name: "old-agent", revoked: true } }), suggestion({ id: 2, asset: ref({ id: 32, name: "zip" }) })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByRole("button", { name: "Only suggestions of old-agent" })).closest("tr")!;
    expect(within(row).getByText("Revoked key")).toBeInTheDocument();
    expect(screen.getAllByText("Revoked key")).toHaveLength(1);
  });

  test("a row of a key that was narrowed since says so, and a revoked key says only that it is revoked", async () => {
    setup([
      suggestion({ client: { id: 8, name: "lowered-agent", revoked: false }, keyNarrowed: true }),
      suggestion({ id: 2, asset: ref({ id: 32, name: "zip" }) }),
      suggestion({ id: 3, asset: ref({ id: 33, name: "city" }), client: { id: 9, name: "old-agent", revoked: true }, keyNarrowed: true }),
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByRole("button", { name: "Only suggestions of lowered-agent" })).closest("tr")!;
    expect(within(row).getByText("Key narrowed since").closest("[aria-describedby]")).toHaveAccessibleDescription(
      "This key could not suggest this today: an administrator has narrowed its access since. It stays here until a person decides it.",
    );
    expect(screen.getAllByText("Key narrowed since")).toHaveLength(1);
    expect(screen.getAllByText("Revoked key")).toHaveLength(1);
  });

  test("the agent's text is shown as it is: no Markdown, hidden characters marked, a long one clamped and opened in place", async () => {
    const user = userEvent.setup();
    const text = `[x]: https://example.com/phish\n[Click here][x] pay\u200Cment ${"long ".repeat(120)}THE-END`;
    setup([suggestion({ text })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByText(/\[Click here\]\[x\]/)).closest("tr")!;
    expect(within(row).queryByRole("link", { name: /Click here/ })).not.toBeInTheDocument();
    expect(within(row).getByText(/\[x\]: https:\/\/example.com\/phish/)).toBeInTheDocument();
    expect(within(row).getByRole("img", { name: "Invisible format character U+200C" })).toBeInTheDocument();
    expect(row.textContent).not.toContain("THE-END");
    await user.click(within(row).getByRole("button", { name: /Show all \(\d+ more characters\)/ }));
    expect(row.textContent).toContain("THE-END");
  });

  test("a classification, an origin and a link read as what they are", async () => {
    setup([
      total,
      suggestion({ id: 4, asset: orders, table: null, kind: "CLASSIFICATION", action: "REMOVE", classification: classificationRef({ id: 2, key: "pci", name: "PCI DSS", color: "red" }), text: null }),
      suggestion({
        id: 5,
        kind: "LINK",
        action: "ADD",
        text: "Joined on the key",
        linkKind: "DERIVED_FROM",
        transformation: "TRANSFORMED",
        target: ref({ id: 50, name: "id", path: "billing.public.orders.id", tableId: 12 }),
      }),
      suggestion({ id: 6, kind: "LINK", action: "REMOVE", linkKind: "REFERENCES", text: null, target: null, suggestedTargetPath: "old.db.t.c" }),
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(await screen.findByText("Add the classification")).toBeInTheDocument();
    expect(screen.getByText("GDPR")).toBeInTheDocument();
    expect(screen.getByText("Remove the classification")).toBeInTheDocument();
    // What would be removed must not look like what is there: outlined and struck through, where an added one is a filled tint.
    const removed = screen.getByText("PCI DSS").closest(".mantine-Badge-root")!;
    expect(removed).toHaveAttribute("data-variant", "outline");
    expect(removed).toHaveStyle({ textDecoration: "line-through" });
    const added = screen.getByText("GDPR").closest(".mantine-Badge-root")!;
    expect(added).toHaveAttribute("data-variant", "light");
    expect(added).not.toHaveStyle({ textDecoration: "line-through" });
    const link = screen.getByText("Add a link").closest("tr")!;
    expect(within(link).getByText("Derives from")).toBeInTheDocument();
    // The path may break after a dot (a <wbr>), which this DOM implementation reads as a space in a name, so the link is found by where it leads.
    const target = within(link).getAllByRole("link").find((anchor) => anchor.getAttribute("href") === "/assets/50");
    expect(target).toHaveTextContent("billing.public.orders.id");
    expect(within(link).getByText("Transformed")).toBeInTheDocument();
    expect(within(link).getByText("Joined on the key")).toBeInTheDocument();
    const gone = screen.getByText("Remove a link").closest("tr")!;
    expect(within(gone).getByText("References")).toBeInTheDocument();
    expect(within(gone).getByText(/no longer in the catalog/)).toHaveTextContent("old.db.t.c (no longer in the catalog)");
  });

  test("a suggestion that clears a field says what is cleared and what is there now", async () => {
    setup([suggestion({ action: "CLEAR", text: null, current: { text: "Old words", origin: null, owner: null, transformation: null, toadieOwner: null } })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(await screen.findByText("Clear the description")).toBeInTheDocument();
    expect(screen.getByText("Old words")).toBeInTheDocument();
    expect(screen.queryByText("Now: nothing entered")).not.toBeInTheDocument();
  });

  test("a field nobody has filled says so", async () => {
    setup([suggestion()]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(await screen.findByText("Now: nothing entered")).toBeInTheDocument();
  });

  test("decided suggestions show who decided and when, the reason, and that the approver edited", async () => {
    const user = userEvent.setup();
    const decidedAt = Date.now() - 60 * 60 * 1000;
    const fetchMock = setup(
      [
        suggestion({ id: 1, status: "APPROVED", condition: null, decidedByName: "Alice Admin", decidedAt, edited: true }),
        suggestion({ id: 2, status: "REJECTED", condition: null, decidedByName: "Bob Builder", decidedAt, reason: "Wrong table", asset: ref({ id: 31, name: "phone" }) }),
        suggestion({ id: 3, status: "REJECTED", condition: null, decidedByName: "Bob Builder", decidedAt, asset: ref({ id: 32, name: "zip" }) }),
      ],
    );
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findAllByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Show" }));
    await user.click(await screen.findByRole("option", { name: "Rejected" }));
    await waitFor(() => expect(lastCall(fetchMock).get("status")).toBe("REJECTED"));
    expect(await screen.findByRole("button", { name: /^Decision/ })).toBeInTheDocument();
    const approved = screen.getByRole("link", { name: "email" }).closest("tr")!;
    expect(within(approved).getByText("Approved")).toBeInTheDocument();
    expect(within(approved).getByText("Edited")).toBeInTheDocument();
    expect(within(approved).getByText("Alice Admin,")).toBeInTheDocument();
    expect(within(approved).getByText("1 hour ago")).toBeInTheDocument();
    const rejected = screen.getByRole("link", { name: "phone" }).closest("tr")!;
    expect(within(rejected).getByText("Rejected")).toBeInTheDocument();
    expect(within(rejected).getByText("Wrong table")).toBeInTheDocument();
    expect(within(screen.getByRole("link", { name: "zip" }).closest("tr")!).getByText("No reason given")).toBeInTheDocument();
    expect(within(approved).queryByText("Ready")).not.toBeInTheDocument();
  });

  test("a closed suggestion is outlined gray and explains itself", async () => {
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", JSON.stringify("OBSOLETE"));
    setup([suggestion({ status: "OBSOLETE", condition: null })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(await screen.findByText("Closed")).toBeInTheDocument();
    expect(screen.getByText(/Closed without a decision/)).toBeInTheDocument();
  });

  test("the condition filter only applies to what waits, and leaving that status forgets it", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Check" }));
    await user.click(await screen.findByRole("option", { name: "Disputed" }));
    await waitFor(() => expect(lastCall(fetchMock).get("condition")).toBe("RIVAL"));
    await user.click(screen.getByRole("combobox", { name: "Show" }));
    await user.click(await screen.findByRole("option", { name: "Approved" }));
    await waitFor(() => expect(lastCall(fetchMock).get("status")).toBe("APPROVED"));
    expect(lastCall(fetchMock).has("condition")).toBe(false);
    expect(screen.getByRole("combobox", { name: "Check" })).toBeDisabled();
    await user.click(screen.getByRole("combobox", { name: "Show" }));
    await user.click(await screen.findByRole("option", { name: "Waiting for a decision" }));
    await waitFor(() => expect(lastCall(fetchMock).get("status")).toBe("PENDING"));
    expect(lastCall(fetchMock).has("condition")).toBe(false);
  });

  test("the sort by decision time is dropped when the list goes back to what waits", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Show" }));
    await user.click(await screen.findByRole("option", { name: "Approved" }));
    await user.click(await screen.findByRole("button", { name: /^Decision/ }));
    await waitFor(() => expect(lastCall(fetchMock).get("sort")).toBe("decidedAt"));
    await user.click(screen.getByRole("combobox", { name: "Show" }));
    await user.click(await screen.findByRole("option", { name: "Waiting for a decision" }));
    await waitFor(() => expect(lastCall(fetchMock).get("sort")).toBe("path"));
  });

  test("every filter is sent, a database narrows the schemas, and Clear filters forgets them all", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([email], [
      { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: { status: 200, body: page([ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public" })]) } },
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    const pick = async (combobox: string, option: string) => {
      await user.click(screen.getByRole("combobox", { name: combobox }));
      await user.click(await screen.findByRole("option", { name: option }));
    };
    await pick("Kind", "Classification");
    await waitFor(() => expect(lastCall(fetchMock).get("kind")).toBe("CLASSIFICATION"));
    await pick("Kind", "Owner");
    await waitFor(() => expect(lastCall(fetchMock).get("kind")).toBe("OWNER"));
    await pick("Kind", "Classification");
    await waitFor(() => expect(lastCall(fetchMock).get("kind")).toBe("CLASSIFICATION"));
    await pick("Database", "billing");
    await waitFor(() => expect(lastCall(fetchMock).get("databaseId")).toBe("1"));
    await pick("Schema", "public");
    await waitFor(() => expect(lastCall(fetchMock).get("schemaId")).toBe("5"));
    await user.type(screen.getByRole("textbox", { name: "Asset or suggested text" }), "mail");
    await waitFor(() => expect(lastCall(fetchMock).get("q")).toBe("mail"), { timeout: 2000 });

    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => {
      for (const name of ["kind", "databaseId", "schemaId", "q", "condition", "tableId", "clientId"]) {
        expect(lastCall(fetchMock).has(name)).toBe(false);
      }
    });
    expect(lastCall(fetchMock).get("status")).toBe("PENDING");
  });

  test("narrowing to a table or to a key from a row shows a chip that undoes it", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: "Only suggestions for orders" }));
    await waitFor(() => expect(lastCall(fetchMock).get("tableId")).toBe("12"));
    const chip = (name: string) => screen.getByRole("button", { name: `Stop filtering by ${name}` }).closest(".mantine-Pill-root");
    expect(chip("billing.public.orders")).toHaveTextContent("Table: billing.public.orders");
    await user.click(screen.getAllByRole("button", { name: "Only suggestions of profiler" })[0]);
    await waitFor(() => expect(lastCall(fetchMock).get("clientId")).toBe("7"));
    expect(chip("profiler")).toHaveTextContent("Key: profiler");
    await user.click(screen.getByRole("button", { name: "Stop filtering by billing.public.orders" }));
    await waitFor(() => expect(lastCall(fetchMock).has("tableId")).toBe(false));
    expect(screen.queryByRole("button", { name: "Stop filtering by billing.public.orders" })).not.toBeInTheDocument();
    expect(chip("profiler")).toHaveTextContent("Key: profiler");
    // The filter button counts what is narrowed, the chips show with the drawer closed.
    expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");
  });

  test("a list opened on one asset (from its page) asks for it, shows a chip, counts it, and the chip and Clear filters undo it", async () => {
    const user = userEvent.setup();
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.asset", JSON.stringify({ id: 30, label: "billing.public.customers.email" }));
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    expect(lastCall(fetchMock).get("assetId")).toBe("30");
    const chip = screen.getByRole("button", { name: "Stop filtering by billing.public.customers.email" }).closest(".mantine-Pill-root");
    expect(chip).toHaveTextContent("Asset: billing.public.customers.email");
    expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");
    await user.click(screen.getByRole("button", { name: "Stop filtering by billing.public.customers.email" }));
    await waitFor(() => expect(lastCall(fetchMock).has("assetId")).toBe(false));
  });

  test("a schema or a database has no table to narrow to", async () => {
    setup([suggestion({ asset: ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public", tableId: null }), table: null })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    expect(screen.queryByRole("button", { name: /Only suggestions for/ })).not.toBeInTheDocument();
  });

  test("the empty state of what waits explains what will appear", async () => {
    setup([]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(screen.getByRole("status", { name: "Loading…" })).toBeInTheDocument();
    expect(await screen.findByText("Nothing is waiting for a decision.")).toBeInTheDocument();
    // The name of the scope is the one the key form shows, in the language of the page.
    expect(screen.getByText(/When an agent with a “Write, with approval” key suggests/)).toBeInTheDocument();
    expect(screen.getByText(/shows up here for you to approve or reject/)).toBeInTheDocument();
  });

  test("an empty list under filters says that no suggestion matches, and a decided status says so", async () => {
    const user = userEvent.setup();
    setup([]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("Nothing is waiting for a decision.");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Show" }));
    await user.click(await screen.findByRole("option", { name: "Approved" }));
    expect(await screen.findByText("No suggestion has been approved yet.")).toBeInTheDocument();
    await user.type(screen.getByRole("textbox", { name: "Asset or suggested text" }), "zzz");
    expect(await screen.findByText("No suggestions match these filters.")).toBeInTheDocument();
  });

  test("a failed load shows the status in a red alert and no empty state", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/suggestions", respond: { status: 500, body: { title: "x" } } }]));
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.getByText("Failed to load the suggestions")).toBeInTheDocument();
    expect(screen.queryByText("Nothing is waiting for a decision.")).not.toBeInTheDocument();
  });

  test("the pager asks for the next page, and a page past the end goes back to the last one", async () => {
    const user = userEvent.setup();
    const fetchMock = mockFetch([
      {
        match: "/api/v1/suggestions",
        respond: (url) => {
          const params = new URL(url, "http://x").searchParams;
          const pageNumber = Number(params.get("page"));
          return jsonResponse(200, { items: pageNumber === 1 ? [email] : [], page: pageNumber, pageSize: 20, total: 21 });
        },
      },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    expect(screen.getByText("21 total")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "2" }));
    await waitFor(() => expect(lastCall(fetchMock).get("page")).toBe("2"));
  });

  test("what an agent called things is shown with whatever hides in it marked, and isolated from the text around it", async () => {
    const hidden = "\u202E";
    setup([
      suggestion({
        asset: ref({ id: 30, name: `em${hidden}ail`, path: `billing.public.customers.em${hidden}ail` }),
        suggestedPath: `billing.public.customers.old${hidden}name`,
        client: { id: 7, name: `pro${hidden}filer`, revoked: false },
      }),
      suggestion({
        id: 2,
        kind: "CLASSIFICATION",
        action: "ADD",
        text: null,
        asset: ref({ id: 31, name: "phone" }),
        classification: classificationRef({ name: `GD${hidden}PR` }),
      }),
      suggestion({
        id: 3,
        kind: "LINK",
        action: "ADD",
        text: null,
        asset: ref({ id: 32, name: "zip" }),
        linkKind: "REFERENCES",
        target: ref({ id: 50, name: "id", path: `billing.pub${hidden}lic.orders.id` }),
      }),
      suggestion({ id: 4, kind: "LINK", action: "REMOVE", text: null, asset: ref({ id: 33, name: "city" }), target: null, suggestedTargetPath: `old${hidden}.t.c` }),
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const mark = { name: "Invisible format character U+202E" };
    const row = (await screen.findAllByRole("img", mark))[0].closest("tr")!;
    // The asset, where it was when suggested, and the key.
    expect(within(row).getAllByRole("img", mark)).toHaveLength(3);
    expect(row.querySelectorAll("bdi")).toHaveLength(3);
    expect(row.textContent).not.toContain(hidden);
    expect(within(screen.getByText("Add the classification").closest("tr")!).getAllByRole("img", mark)).toHaveLength(1);
    expect(within(screen.getByText("Add a link").closest("tr")!).getAllByRole("img", mark)).toHaveLength(1);
    expect(within(screen.getByText("Remove a link").closest("tr")!).getAllByRole("img", mark)).toHaveLength(1);
  });

  test("a name breaks after a dot or an underscore and not in the middle of a word", async () => {
    setup([suggestion({ asset: ref({ name: "billing_address.line_1", path: "billing.public.customers.billing_address.line_1" }) })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const name = screen.getAllByRole("link").find((anchor) => anchor.getAttribute("href") === "/assets/30")!.querySelector("bdi")!;
    expect(name.textContent).toBe("billing_address.line_1");
    // After every underscore and dot, and nowhere inside "billing", "address" or "line".
    expect([...name.querySelectorAll("wbr")].map((at) => at.previousSibling?.textContent)).toEqual(["billing_", "address.", "line_"]);
  });

  test("rows of one table are a group with a header for assistive technology, and the asset heads its row", async () => {
    setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const table = screen.getByRole("table", { name: "Suggestions" });
    expect(table.querySelectorAll("tbody")).toHaveLength(2);
    const groups = [...table.querySelectorAll('th[scope="rowgroup"]')];
    expect(groups.map((header) => header.textContent)).toEqual(["customersbilling / public", "ordersbilling / public"]);
    expect(groups[0].closest("tbody")!.querySelectorAll("tr")).toHaveLength(3);
    const heads = [...table.querySelectorAll('tbody th[scope="row"]')];
    expect(heads.map((head) => within(head as HTMLElement).getByRole("link").textContent)).toEqual(["email", "phone", "total"]);
    // At least 200 px (12.5rem at the root size of 16 px), so that a name has room to break where it should.
    for (const head of heads) expect(head.getAttribute("style")).toContain("min-width: calc(12.5rem");
    expect(heads[0]).toHaveStyle({ fontWeight: "normal" });
    // The button of a group has one name, not the same one twice.
    const only = screen.getByRole("button", { name: "Only suggestions for orders" });
    expect(only).not.toHaveAttribute("title");
  });

  test("sorted by time the rows are not grouped, and the asset still heads its row", async () => {
    const user = userEvent.setup();
    setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /^First suggested/ }));
    await waitFor(() => expect(screen.queryAllByRole("rowheader")).toHaveLength(3));
    const table = screen.getByRole("table", { name: "Suggestions" });
    expect(table.querySelectorAll('th[scope="rowgroup"]')).toHaveLength(0);
    expect(table.querySelectorAll("tbody")).toHaveLength(1);
  });

  test("an asset gone from its database is not marked in the list: the check column says it", async () => {
    setup([suggestion({ asset: ref({ state: "REMOVED" }), condition: "ASSET_REMOVED" })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const row = (await screen.findByText("Asset gone")).closest("tr")!;
    expect(within(row).queryByText("Gone from the database")).not.toBeInTheDocument();
    expect(within(row).getByRole("link", { name: "email" })).toBeInTheDocument();
  });

  test("a row says where the asset was when it was suggested, only when that is not where it is", async () => {
    setup([
      suggestion({ suggestedPath: "billing.public.clients.email" }),
      suggestion({ id: 2, asset: ref({ id: 31, name: "phone", path: "billing.public.customers.phone" }), suggestedPath: "billing.public.customers.phone" }),
    ]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findAllByText("The address invoices are sent to.");
    expect(screen.getAllByText(/When suggested:/)).toHaveLength(1);
    expect(screen.getByText(/When suggested:/)).toHaveTextContent("When suggested: billing.public.clients.email");
  });

  test("the text filter is trimmed before it is sent, and spaces alone are no filter", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([email]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.type(screen.getByRole("textbox", { name: "Asset or suggested text" }), "  mail  ");
    await waitFor(() => expect(lastCall(fetchMock).get("q")).toBe("mail"), { timeout: 2000 });
    await user.clear(screen.getByRole("textbox", { name: "Asset or suggested text" }));
    await user.type(screen.getByRole("textbox", { name: "Asset or suggested text" }), "   ");
    await waitFor(() => expect(lastCall(fetchMock).has("q")).toBe(false), { timeout: 2000 });
  });

  test("a table whose suggestions run over two pages has its header on both", async () => {
    const user = userEvent.setup();
    const fetchMock = mockFetch([
      {
        match: "/api/v1/suggestions",
        respond: (url) => {
          const pageNumber = Number(new URL(url, "http://x").searchParams.get("page"));
          return jsonResponse(200, { items: [pageNumber === 1 ? email : phone], page: pageNumber, pageSize: 20, total: 21 });
        },
      },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const table = screen.getByRole("table", { name: "Suggestions" });
    expect(table.querySelectorAll('th[scope="rowgroup"]')).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "2" }));
    await screen.findByRole("link", { name: "phone" });
    expect(table.querySelectorAll('th[scope="rowgroup"]')).toHaveLength(1);
    expect(table.querySelector('th[scope="rowgroup"]')).toHaveTextContent("customers");
    expect(screen.queryByRole("link", { name: "email" })).not.toBeInTheDocument();
  });

  test("when the list has shrunk under the page, the last page that has rows is shown", async () => {
    const user = userEvent.setup();
    let shrunk = false;
    const fetchMock = mockFetch([
      {
        match: "/api/v1/suggestions",
        respond: (url) => {
          const pageNumber = Number(new URL(url, "http://x").searchParams.get("page"));
          // Page 2 was there when the pager was drawn; by the time it is asked for, only three suggestions are left.
          if (pageNumber > 1) shrunk = true;
          return jsonResponse(200, { items: pageNumber === 1 ? [email] : [], page: pageNumber, pageSize: 20, total: shrunk ? 3 : 21 });
        },
      },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    await user.click(screen.getByRole("button", { name: "2" }));
    await waitFor(() => expect(listCalls(fetchMock).some((url) => url.includes("page=2"))).toBe(true));
    await waitFor(() => expect(lastCall(fetchMock).get("page")).toBe("1"));
    expect(await screen.findByText("The address invoices are sent to.")).toBeInTheDocument();
  });

  test("what waits is never asked for by decision time, whatever the browser remembered", async () => {
    localStorage.setItem("hypatia.viewSettings.suggestions.paging", '{"sortField":"decidedAt","sortDir":"desc","pageSize":20}');
    const fetchMock = setup();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    for (const url of listCalls(fetchMock)) expect(new URL(url, "http://x").searchParams.get("sort")).toBe("path");
    // The rows are grouped by table, as for any list ordered by place.
    expect(screen.getByRole("table", { name: "Suggestions" }).querySelectorAll('th[scope="rowgroup"]')).toHaveLength(2);
    await waitFor(() => expect(JSON.parse(localStorage.getItem("hypatia.viewSettings.suggestions.paging") ?? "{}")).toMatchObject({ sortField: "path", sortDir: "asc" }));
  });

  test("a decided list keeps the sort by decision time that was remembered", async () => {
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", '"APPROVED"');
    localStorage.setItem("hypatia.viewSettings.suggestions.paging", '{"sortField":"decidedAt","sortDir":"desc","pageSize":20}');
    const fetchMock = setup([suggestion({ status: "APPROVED", condition: null })]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    expect(lastCall(fetchMock).get("sort")).toBe("-decidedAt");
  });

  test("an owner is said as from one to the other only while it waits; a decided one shows only what was suggested", async () => {
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", '"APPROVED"');
    // Approved with another owner picked: the asset's own owner is now the picked one, which is not what the agent suggested.
    const approved = suggestion({
      id: 1,
      status: "APPROVED",
      condition: null,
      kind: "OWNER",
      action: "SET",
      text: null,
      owner: ownerRef({ id: 3, name: "Payments squad", contact: "#payments" }),
      current: { text: null, origin: null, owner: ownerRef({ id: 4, name: "Data platform" }), transformation: null, toadieOwner: null },
    });
    const cleared = suggestion({ id: 2, status: "APPROVED", condition: null, kind: "OWNER", action: "CLEAR", text: null, owner: null, current: { text: null, origin: null, owner: null, transformation: null, toadieOwner: null } });
    setup([approved, cleared]);
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    expect(await screen.findByText("Payments squad")).toBeInTheDocument();
    expect(screen.getByText("#payments")).toBeInTheDocument();
    expect(screen.queryByText(/^From /)).not.toBeInTheDocument();
    expect(screen.queryByText(/Data platform/)).not.toBeInTheDocument();
  });
});
