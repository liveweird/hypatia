import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import { QueryClient } from "@tanstack/react-query";
import Owners from "./Owners";
import OwnerFormModal from "../components/OwnerFormModal";
import type { Owner } from "../api/owners";
import { toadieSettings } from "../test/assetFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

function owner(overrides: Partial<Owner> = {}): Owner {
  return {
    id: 1,
    key: "payments-squad",
    name: "Payments squad",
    contact: "#payments",
    description: "Answers for the billing databases",
    assetCount: 4,
    toadieTeam: null,
    ...overrides,
  };
}

const PAYMENTS = owner();
// The form of an owner asks whether Toadie is read.
const NOT_READ: MockRoute = { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(null) } };
const RETAIL = owner({ id: 2, key: "retail-tribe", name: "Retail tribe", contact: null, description: null, assetCount: 1 });

function renderPage(queryClient?: QueryClient) {
  return renderWithProviders(
    <Routes>
      <Route path="/owners" element={<Owners />} />
      <Route path="/" element={<div data-testid="home" />} />
    </Routes>,
    { route: "/owners", queryClient },
  );
}

describe("Owners page", () => {
  beforeEach(() => {
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a non-admin is sent home without a request", () => {
    localStorage.setItem(ROLES_KEY, "[]");
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderPage();
    expect(screen.getByTestId("home")).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("lists the owners with key, contact as plain text, description and usage", async () => {
    const markup = owner({ id: 3, key: "markup", name: "Markup", contact: "<b>bold</b>", description: null, assetCount: 0 });
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS, RETAIL, markup] } } }]));
    renderPage();

    const table = await screen.findByRole("table", { name: "Owners" });
    expect(within(table).getByText("Payments squad")).toBeInTheDocument();
    expect(within(table).getByText("payments-squad")).toBeInTheDocument();
    expect(within(table).getByText("#payments")).toBeInTheDocument();
    expect(within(table).getByText("Answers for the billing databases")).toBeInTheDocument();
    expect(within(table).getByText("4 assets")).toBeInTheDocument();
    expect(within(table).getByText("1 asset")).toBeInTheDocument();
    expect(within(table).getByText("<b>bold</b>")).toBeInTheDocument();
    expect(table.querySelector("b")).toBeNull();
  });

  test("an empty list says what owners are for, and a load failure is reported", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 200, body: { items: [] } } }]));
    const { unmount } = renderPage();
    expect(await screen.findByText("No owners yet")).toBeInTheDocument();
    expect(screen.getByText(/the team that answers for a database, schema or table/)).toBeInTheDocument();
    unmount();
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 500, body: {} } }]));
    renderPage();
    expect(await screen.findByText("Failed to load owners")).toBeInTheDocument();
  });

  test("a form opened again before it has faded out remembers nothing of the owner it just added", async () => {
    const sent: string[] = [];
    vi.stubGlobal(
      "fetch",
      mockFetch([
        NOT_READ,
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [] } } },
        {
          method: "POST",
          match: "/api/v1/owners",
          respond: (_url, init) => {
            sent.push((JSON.parse(String(init?.body)) as { key: string }).key);
            return jsonResponse(201, RETAIL);
          },
        },
      ]),
    );
    const user = userEvent.setup();
    const onClose = vi.fn();
    const modal = (opening: number) => <OwnerFormModal opened opening={opening} owner={null} onClose={onClose} />;
    const { rerender } = renderWithProviders(modal(1));
    const field = (name: string) => screen.findByRole("textbox", { name });
    await user.type(await field("Key"), "retail-tribe");
    await user.type(await field("Name"), "Retail tribe");
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));

    rerender(modal(2));
    expect(await field("Key")).toHaveValue("");
    await user.type(await field("Key"), "another");
    await user.type(await field("Name"), "Another");
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent).toEqual(["retail-tribe", "another"]));
  });

  test("adding sends the form, and a duplicate key or name is a 409 message", async () => {
    let body: unknown = null;
    let conflict = true;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        NOT_READ,
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        {
          method: "POST",
          match: "/api/v1/owners",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return conflict ? jsonResponse(409, { status: 409 }) : jsonResponse(201, RETAIL);
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "New owner" }));
    const dialog = await screen.findByRole("dialog");
    const submit = within(dialog).getByRole("button", { name: "Create" });
    expect(submit).toBeDisabled();
    await user.type(within(dialog).getByLabelText(/^Key/), "Bad Key");
    expect(within(dialog).getByText(/Use lowercase letters and digits/)).toBeInTheDocument();
    await user.clear(within(dialog).getByLabelText(/^Key/));
    await user.type(within(dialog).getByLabelText(/^Key/), "retail-tribe");
    await user.type(within(dialog).getByLabelText(/^Name/), "  Retail tribe ");
    await user.type(within(dialog).getByLabelText(/^Contact/), "retail@example.test");
    await user.click(submit);

    expect(await within(dialog).findByText(/Another owner already has this key or name/)).toBeInTheDocument();
    expect(body).toEqual({ key: "retail-tribe", name: "Retail tribe", contact: "retail@example.test", description: null });
    conflict = false;
    await user.click(submit);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("editing puts the row's id and clears a blank contact", async () => {
    let url = "";
    let body: unknown = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        NOT_READ,
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        {
          method: "PUT",
          match: "/api/v1/owners/1",
          respond: (u, init) => {
            url = u;
            body = JSON.parse(String(init?.body));
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit Payments squad" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByLabelText(/^Key/)).toHaveValue("payments-squad");
    expect(within(dialog).getByLabelText(/^Contact/)).toHaveValue("#payments");
    await user.clear(within(dialog).getByLabelText(/^Contact/));
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(url).toBe("/api/v1/owners/1"));
    expect(body).toEqual({
      key: "payments-squad",
      name: "Payments squad",
      contact: null,
      description: "Answers for the billing databases",
    });
  });

  test("deleting an owner in use is refused with an explanation", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        { method: "DELETE", match: "/api/v1/owners/1", respond: { status: 409, body: { status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Delete Payments squad" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(await within(dialog).findByText(/Assets still have this owner/)).toBeInTheDocument();
  });

  test("a deleted owner is gone from the refreshed list", async () => {
    let items = [PAYMENTS, RETAIL];
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: () => jsonResponse(200, { items }) },
        {
          method: "DELETE",
          match: "/api/v1/owners/1",
          respond: () => {
            items = [RETAIL];
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Delete Payments squad" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(screen.queryByText("Payments squad")).not.toBeInTheDocument());
    expect(screen.getByText("Retail tribe")).toBeInTheDocument();
  });

  test("a deleted owner makes the cached assets, graph and query vocabulary stale, since they show or offer the owner", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        { method: "DELETE", match: "/api/v1/owners/1", respond: new Response(null, { status: 204 }) },
      ]),
    );
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["assets", "detail", 10], { asset: { owner: { id: 1 } } });
    // The graph's nodes name an owner, and the query vocabulary offers the owners' keys.
    queryClient.setQueryData(["graph", "TABLE"], { nodes: [] });
    queryClient.setQueryData(["queries", "vocabulary"], { labels: [] });
    const user = userEvent.setup();
    renderPage(queryClient);
    await user.click(await screen.findByRole("button", { name: "Delete Payments squad" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(queryClient.getQueryState(["assets", "detail", 10])?.isInvalidated).toBe(true));
    expect(queryClient.getQueryState(["graph", "TABLE"])?.isInvalidated).toBe(true);
    expect(queryClient.getQueryState(["queries", "vocabulary"])?.isInvalidated).toBe(true);
  });

  test("closing the form returns the focus to the button that opened it, and a new opening starts fresh", async () => {
    vi.stubGlobal("fetch", mockFetch([NOT_READ, { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } }]));
    const user = userEvent.setup();
    renderPage();
    const add = await screen.findByRole("button", { name: "New owner" });
    await user.click(add);
    let dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByLabelText(/^Key/), "left-over");
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(add).toHaveFocus());
    await user.click(add);
    dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByLabelText(/^Key/)).toHaveValue("");
  });
});

type Team = NonNullable<Owner["toadieTeam"]>;

function team(overrides: Partial<Team> = {}): Team {
  return { identifier: "payments-squad", title: "Payments Squad", state: "CURRENT", goneSince: null, nameFollows: true, ...overrides };
}

const TIED = owner({ name: "Payments Squad", toadieTeam: team() });

const ENTITIES = [
  { blueprint: "_team", identifier: "payments-squad", title: "Payments Squad" },
  { blueprint: "_team", identifier: "retail-tribe", title: "Retail Tribe" },
];

/** `applied`: the server did what was asked all the same, and only its answer says otherwise. */
type Refusal = { status: number; body: Record<string, unknown>; applied?: boolean };

/**
 * A server with a list of owners whose tie and untie do what they say, unless `refuse` answers for them. `sent` holds the writes,
 * in the order they came.
 */
function server({
  items,
  read = true,
  copyRead = true,
  teams = ENTITIES,
  tieAfter,
  refuse = {},
}: {
  items: Owner[];
  read?: boolean;
  copyRead?: boolean;
  teams?: typeof ENTITIES;
  /** The tie is answered only once this settles. */
  tieAfter?: Promise<void>;
  refuse?: { put?: Refusal; post?: Refusal; tie?: Refusal; untie?: Refusal; delete?: Refusal };
}) {
  const state = { items, refuse };
  const sent: string[] = [];
  const searched: string[] = [];
  const change = (id: number, change: Partial<Owner>) => {
    state.items = state.items.map((item) => (item.id === id ? { ...item, ...change } : item));
  };
  const idOf = (url: string) => Number(url.split("/")[4]);
  const write = (name: keyof typeof refuse, url: string, init: RequestInit | undefined, done: () => Response) => {
    sent.push(`${init?.method} ${url}${init?.body ? ` ${String(init.body)}` : ""}`);
    const refusal = state.refuse[name];
    if (!refusal) return done();
    if (refusal.applied) done();
    return jsonResponse(refusal.status, refusal.body);
  };
  const noContent = () => new Response(null, { status: 204 });
  vi.stubGlobal(
    "fetch",
    mockFetch([
      { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(null, { enabled: read }) } },
      {
        match: "/api/v1/toadie/entities",
        respond: (url) => {
          searched.push(url);
          return jsonResponse(200, { items: copyRead ? teams : [], copyRead, truncated: false });
        },
      },
      { match: "/api/v1/owners", respond: () => jsonResponse(200, { items: state.items }) },
      {
        method: "POST",
        match: "/api/v1/owners",
        respond: (url, init) =>
          write("post", url, init, () => {
            const added = owner({ id: 7, ...(JSON.parse(String(init?.body)) as Partial<Owner>), assetCount: 0 });
            state.items = [...state.items, added];
            return jsonResponse(201, added);
          }),
      },
      {
        method: "PUT",
        match: /\/api\/v1\/owners\/\d+\/toadie-team$/,
        respond: async (url, init) => {
          await tieAfter;
          return write("tie", url, init, () => {
            const { identifier } = JSON.parse(String(init?.body)) as { identifier: string };
            const title = teams.find((entity) => entity.identifier === identifier)?.title ?? identifier;
            change(idOf(url), { name: title, toadieTeam: team({ identifier, title }) });
            return noContent();
          });
        },
      },
      {
        method: "DELETE",
        match: /\/api\/v1\/owners\/\d+\/toadie-team$/,
        respond: (url, init) =>
          write("untie", url, init, () => {
            change(idOf(url), { toadieTeam: null });
            return noContent();
          }),
      },
      { method: "PUT", match: /\/api\/v1\/owners\/\d+$/, respond: (url, init) => write("put", url, init, noContent) },
      { method: "DELETE", match: /\/api\/v1\/owners\/\d+$/, respond: (url, init) => write("delete", url, init, noContent) },
    ]),
  );
  return { state, sent, searched };
}

/** The write of an owner with what `PAYMENTS` has besides its name. */
const saved = (name: string, id = 1) =>
  `PUT /api/v1/owners/${id} ${JSON.stringify({ key: "payments-squad", name, contact: "#payments", description: "Answers for the billing databases" })}`;

describe("Owners page and the teams of Toadie", () => {
  beforeEach(() => {
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  async function openForm(user: ReturnType<typeof userEvent.setup>, button = "Edit Payments squad") {
    await user.click(await screen.findByRole("button", { name: button }));
    return screen.findByRole("dialog");
  }

  async function pickTeam(user: ReturnType<typeof userEvent.setup>, dialog: HTMLElement, option: string) {
    await user.click(await within(dialog).findByRole("combobox", { name: "Team in Toadie" }));
    await user.click(await screen.findByRole("option", { name: option }));
  }

  const submit = (user: ReturnType<typeof userEvent.setup>, dialog: HTMLElement, name = "Save") =>
    user.click(within(dialog).getByRole("button", { name }));

  const closed = () => waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

  test("shows the team an owner is tied to, that a team is gone, and that its name could not be taken", async () => {
    server({
      items: [
        TIED,
        owner({ id: 2, key: "retail-tribe", name: "Retail", toadieTeam: team({ identifier: "retail", title: "Retail Tribe", state: "GONE" }) }),
        owner({ id: 3, key: "platform", name: "Platform", toadieTeam: team({ identifier: "platform-tribe", title: "Platform Tribe", nameFollows: false }) }),
        owner({ id: 4, key: "lost", name: "Lost", toadieTeam: team({ identifier: "", title: "", state: "GONE" }) }),
        owner({ id: 5, key: "free", name: "Free" }),
      ],
    });
    renderPage();
    const table = await screen.findByRole("table", { name: "Owners" });
    expect(within(table).getByRole("columnheader", { name: "Team in Toadie" })).toBeInTheDocument();
    const row = (key: string) => within(table).getByRole("button", { name: `Edit ${key}` }).closest("tr") as HTMLElement;
    const tied = within(row("Payments Squad"));
    expect(tied.getAllByText("Payments Squad")).toHaveLength(2);
    expect(tied.queryByText(/No longer in Toadie/)).not.toBeInTheDocument();
    expect(tied.queryByText(/could not be taken/)).not.toBeInTheDocument();
    expect(within(row("Retail")).getByText("Retail Tribe")).toBeInTheDocument();
    expect(within(row("Retail")).getByText("No longer in Toadie")).toBeInTheDocument();
    expect(
      within(row("Platform")).getByText("Toadie's name could not be taken: another owner has it, or it is too long"),
    ).toBeInTheDocument();
    expect(within(row("Lost")).getByText("No longer in Toadie")).toBeInTheDocument();
    expect(within(row("Free")).getByText("—")).toBeInTheDocument();
  });

  test("where no owner is tied there is no column for teams", async () => {
    server({ items: [PAYMENTS] });
    renderPage();
    const table = await screen.findByRole("table", { name: "Owners" });
    expect(within(table).queryByRole("columnheader", { name: "Team in Toadie" })).not.toBeInTheDocument();
  });

  test("picking a team saves the owner and then ties it, searching the teams alone", async () => {
    const { sent, searched } = server({ items: [PAYMENTS] });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    await pickTeam(user, dialog, "Retail Tribe (retail-tribe)");
    expect(searched[0]).toBe("/api/v1/toadie/entities?blueprint=_team");
    expect(sent).toEqual([]);
    await submit(user, dialog);
    await closed();
    expect(sent).toEqual([saved("Payments squad"), 'PUT /api/v1/owners/1/toadie-team {"identifier":"retail-tribe"}']);
  });

  test("while tied the name is read-only and says why, and saving what is left keeps name and tie", async () => {
    const { sent } = server({ items: [TIED] });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "Edit Payments Squad");
    const name = within(dialog).getByLabelText(/^Name/);
    expect(name).toHaveAttribute("readonly");
    expect(name).toHaveAccessibleDescription("The name cannot be changed while the owner is tied to a team in Toadie");
    expect(await within(dialog).findByRole("combobox", { name: "Team in Toadie" })).toHaveValue("Payments Squad");
    await submit(user, dialog);
    await closed();
    expect(sent).toEqual([saved("Payments Squad")]);
  });

  test("clearing the picker unties on saving", async () => {
    const { sent } = server({ items: [TIED] });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "Edit Payments Squad");
    // By the keyboard: the button goes away with the value, and the focus goes back to the search box.
    (await within(dialog).findByRole("button", { name: "Remove the tie to the team" })).focus();
    await user.keyboard("{Enter}");
    expect(within(dialog).getByRole("combobox", { name: "Team in Toadie" })).toHaveFocus();
    expect(sent).toEqual([]);
    await submit(user, dialog);
    await closed();
    expect(sent).toEqual([saved("Payments Squad"), "DELETE /api/v1/owners/1/toadie-team"]);
  });

  test("where Toadie is not read there is no picker, and a tie that exists can still be taken off", async () => {
    const { sent, searched } = server({ items: [TIED], read: false });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "Edit Payments Squad");
    expect(within(dialog).queryByRole("combobox")).not.toBeInTheDocument();
    expect(within(dialog).getByText("Payments Squad")).toBeInTheDocument();
    const remove = within(dialog).getByRole("checkbox", { name: "Remove the tie to the team" });
    await user.click(remove);
    await user.click(remove);
    await user.click(remove);
    await submit(user, dialog);
    await closed();
    expect(sent).toEqual([saved("Payments Squad"), "DELETE /api/v1/owners/1/toadie-team"]);
    expect(searched).toEqual([]);
  });

  test("checking the box and unchecking it again keeps the tie", async () => {
    const { sent } = server({ items: [TIED], read: false });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "Edit Payments Squad");
    const remove = within(dialog).getByRole("checkbox", { name: "Remove the tie to the team" });
    await user.click(remove);
    await user.click(remove);
    await submit(user, dialog);
    await closed();
    expect(sent).toEqual([saved("Payments Squad")]);
  });

  test("where the copy of Toadie has not been read the picker says so, not that no team matches", async () => {
    server({ items: [PAYMENTS], copyRead: false });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    await user.click(await within(dialog).findByRole("combobox", { name: "Team in Toadie" }));
    expect(await screen.findByText("Toadie has not been read yet")).toBeInTheDocument();
    expect(screen.queryByText("No matching team in Toadie")).not.toBeInTheDocument();
  });

  test("a title with characters that draw nothing is marked in the list and left without them in the picker", async () => {
    const hidden = "Pay\u202Ements";
    server({ items: [owner({ toadieTeam: team({ title: hidden }) })] });
    const user = userEvent.setup();
    renderPage();
    const table = await screen.findByRole("table", { name: "Owners" });
    expect(table.textContent).not.toContain("\u202E");
    expect(within(table).getByRole("img", { name: /U\+202E/ })).toBeInTheDocument();
    const dialog = await openForm(user);
    const picker = await within(dialog).findByRole("combobox", { name: "Team in Toadie" });
    expect((picker as HTMLInputElement).value).toBe("Payments");
  });

  test("where Toadie is not read an untied owner has nothing about teams", async () => {
    server({ items: [PAYMENTS], read: false });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    expect(within(dialog).queryByText("Team in Toadie")).not.toBeInTheDocument();
    expect(within(dialog).queryByRole("checkbox")).not.toBeInTheDocument();
    expect(within(dialog).getByLabelText(/^Name/)).not.toHaveAttribute("readonly");
  });

  test("a gone team is named as gone, and picking the team made again under its identifier ties anew", async () => {
    const gone = owner({ toadieTeam: team({ state: "GONE" }) });
    const { sent } = server({ items: [gone] });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    const picker = await within(dialog).findByRole("combobox", { name: "Team in Toadie" });
    expect(picker).toHaveValue("Payments Squad (no longer in Toadie)");
    // Saved as it is, nothing is sent about the team.
    await submit(user, dialog);
    await closed();
    expect(sent).toEqual([saved("Payments squad")]);
    const again = await openForm(user);
    await pickTeam(user, again, "Payments Squad (payments-squad)");
    await submit(user, again);
    await closed();
    expect(sent.at(-1)).toBe('PUT /api/v1/owners/1/toadie-team {"identifier":"payments-squad"}');
  });

  test("deleting a tied owner says to untie it first", async () => {
    server({ items: [TIED], refuse: { delete: { status: 409, body: { type: "urn:hypatia:owner-tied" } } } });
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Delete Payments Squad" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(await within(dialog).findByText("Tied to a team in Toadie; untie it first")).toBeInTheDocument();
  });

  async function refusedTie(refusal: Refusal, others: Owner[] = []) {
    const result = server({ items: [PAYMENTS, ...others], refuse: { tie: refusal } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    await pickTeam(user, dialog, "Retail Tribe (retail-tribe)");
    await submit(user, dialog);
    expect(await within(dialog).findByText("The owner was saved, but the team was not tied")).toBeInTheDocument();
    return { ...result, user, dialog };
  }

  const taken = { type: "urn:hypatia:toadie-team-taken" };

  test.each([
    ["the owner that instance leads to", { status: 409, body: { ...taken, instance: "/api/v1/owners/2" } }, "“Retail” already has this team."],
    ["no owner where instance leads to none of the list", { status: 409, body: { ...taken, instance: "/api/v1/owners/99" } }, "Another owner already has this team."],
    ["no owner where there is no instance", { status: 409, body: taken }, "Another owner already has this team."],
    ["that Toadie cannot be tied to yet", { status: 409, body: { type: "urn:hypatia:toadie-not-ready" } }, /Toadie has not been read yet, or a reading of it is held back/],
    ["that reading is switched off", { status: 409, body: { type: "urn:hypatia:toadie-not-enabled" } }, /Reading Toadie is switched off/],
    ["that the reading is being saved", { status: 409, body: { type: "urn:hypatia:database-busy", databases: [] } }, /being saved, so the tie was not changed/],
    ["that the team is gone", { status: 400, body: {} }, "This team is no longer in Toadie. Search for it again."],
  ])("a refused tie says %s", async (_what, refusal, message) => {
    const { dialog } = await refusedTie(refusal, [owner({ id: 2, key: "retail", name: "Retail" })]);
    expect(within(dialog).getByText(message)).toBeInTheDocument();
  });

  test("after a refused tie the form stays, and saving again sends both", async () => {
    const { sent, state, user, dialog } = await refusedTie({ status: 500, body: {} });
    expect(within(dialog).getByText("Action failed (500)")).toBeInTheDocument();
    expect(within(dialog).getByRole("combobox", { name: "Team in Toadie" })).toHaveValue("Retail Tribe (retail-tribe)");
    state.refuse.tie = undefined;
    await submit(user, dialog);
    await closed();
    const tie = 'PUT /api/v1/owners/1/toadie-team {"identifier":"retail-tribe"}';
    expect(sent).toEqual([saved("Payments squad"), tie, saved("Payments squad"), tie]);
  });

  test("a tie that failed but shows in the list locks the name, which the next save sends as it is stored", async () => {
    const { sent, state } = server({ items: [PAYMENTS], refuse: { tie: { status: 500, body: {}, applied: true } } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    const name = within(dialog).getByLabelText(/^Name/);
    expect(name).not.toHaveAttribute("readonly");
    await pickTeam(user, dialog, "Retail Tribe (retail-tribe)");
    await submit(user, dialog);
    expect(await within(dialog).findByText("The owner was saved, but the team was not tied")).toBeInTheDocument();
    expect(name).toHaveAttribute("readonly");
    expect(name).toHaveValue("Retail Tribe");
    state.refuse.tie = undefined;
    await submit(user, dialog);
    await closed();
    expect(sent[2]).toBe(saved("Retail Tribe"));
  });

  test("the form does not close while it saves, so a tie that fails is told", async () => {
    let release = () => {};
    const tieAfter = new Promise<void>((resolve) => {
      release = resolve;
    });
    server({ items: [PAYMENTS], tieAfter, refuse: { tie: { status: 500, body: {} } } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    await pickTeam(user, dialog, "Retail Tribe (retail-tribe)");
    await submit(user, dialog);
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeDisabled());
    await user.keyboard("{Escape}");
    await user.click(within(dialog).getByRole("button", { name: "Close" }));
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    release();
    expect(await within(dialog).findByText("The owner was saved, but the team was not tied")).toBeInTheDocument();
    await user.keyboard("{Escape}");
    await closed();
  });

  test("an owner that was added and not tied is changed by the next save, not added twice", async () => {
    const { sent, state } = server({ items: [], refuse: { tie: { status: 409, body: taken } } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "New owner");
    await user.type(within(dialog).getByLabelText(/^Key/), "retail");
    await user.type(within(dialog).getByLabelText(/^Name/), "Retail");
    await pickTeam(user, dialog, "Retail Tribe (retail-tribe)");
    await submit(user, dialog, "Create");
    expect(await within(dialog).findByText("The owner was added, but the team was not tied")).toBeInTheDocument();
    expect(await screen.findByRole("table", { name: "Owners", hidden: true })).toHaveTextContent("retail");
    state.refuse.tie = undefined;
    await submit(user, dialog);
    await closed();
    expect(sent.map((line) => line.split(" ").slice(0, 2).join(" "))).toEqual([
      "POST /api/v1/owners",
      "PUT /api/v1/owners/7/toadie-team",
      "PUT /api/v1/owners/7",
      "PUT /api/v1/owners/7/toadie-team",
    ]);
  });

  test("a refused untie says that the owner was saved and the tie stays", async () => {
    server({ items: [TIED], refuse: { untie: { status: 500, body: {} } } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "Edit Payments Squad");
    await user.click(await within(dialog).findByRole("button", { name: "Remove the tie to the team" }));
    await submit(user, dialog);
    expect(await within(dialog).findByText("The owner was saved, but the tie was not removed")).toBeInTheDocument();
  });

  test("an untie that finds no tie is done", async () => {
    const { sent } = server({ items: [TIED], refuse: { untie: { status: 404, body: {} } } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user, "Edit Payments Squad");
    await user.click(await within(dialog).findByRole("button", { name: "Remove the tie to the team" }));
    await submit(user, dialog);
    await closed();
    expect(sent.at(-1)).toBe("DELETE /api/v1/owners/1/toadie-team");
  });

  test("an owner that could not be saved is not tied", async () => {
    const { sent } = server({ items: [PAYMENTS], refuse: { put: { status: 409, body: {} } } });
    const user = userEvent.setup();
    renderPage();
    const dialog = await openForm(user);
    await pickTeam(user, dialog, "Retail Tribe (retail-tribe)");
    await submit(user, dialog);
    expect(await within(dialog).findByText("Failed to save the owner")).toBeInTheDocument();
    expect(sent).toEqual([saved("Payments squad")]);
  });
});
