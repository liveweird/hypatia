import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { notifications } from "@mantine/notifications";
import IntegrationClients from "./IntegrationClients";
import type { IntegrationClient } from "../api/integrationClients";
import { TOKEN_KEY } from "../api/session";
import { database } from "../test/databaseFixtures";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

// The card about reading Toadie asks for itself; it has its own tests (`ToadieConnectionCard.test.tsx`), and these count their requests.
vi.mock("../components/ToadieConnectionCard", () => ({ default: () => null }));
// So does the notice about agent access (`AgentAccessNotice.test.tsx`).
vi.mock("../components/AgentAccessNotice", () => ({ default: () => null }));

type User = ReturnType<typeof userEvent.setup>;

const NAMES: Record<number, string> = { 1: "billing", 2: "crm", 3: "dwh" };

function key(over: Partial<IntegrationClient> = {}): IntegrationClient {
  return {
    id: 1,
    name: "agent",
    createdAt: 1_700_000_000_000,
    createdByName: "Ada Admin",
    revoked: false,
    scope: "write",
    seesAll: false,
    seesDatabaseIds: [1, 2],
    changesAll: false,
    changesDatabaseIds: [2],
    accessRevision: 3,
    ...over,
  };
}

const CHANGED = { type: "urn:hypatia:access-changed", title: "Conflict", status: 409 };
const busy = (databases: string[]) => ({ type: "urn:hypatia:database-busy", title: "Conflict", status: 409, databases });

/** The server as these tests need it: the keys, the databases (paged), and what the next writes are answered with. */
function serve({
  keys = [key()],
  databases = NAMES,
  answers = [] as Array<{ status: number; body?: unknown }>,
  fresh = undefined as IntegrationClient | 404 | undefined,
} = {}) {
  const server = {
    databases: { ...databases } as Record<number, string>,
    answers: [...answers],
    writes: [] as Array<{ method: string; url: string; body: unknown }>,
  };
  const fetchMock = vi.fn((url: string, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    const [path, query] = url.split("?");
    if (method !== "GET") {
      server.writes.push({ method, url: path, body: JSON.parse(init?.body as string) });
      const answer = server.answers.shift();
      if (answer) return Promise.resolve(jsonResponse(answer.status, answer.body ?? { title: "No", status: answer.status }));
      if (method === "POST") return Promise.resolve(jsonResponse(201, { client: key({ id: 9, name: "new" }), apiKey: "hypatia_int_new" }));
      return Promise.resolve(new Response(null, { status: 204 }));
    }
    if (path === "/api/v1/databases") {
      const page = Number(new URLSearchParams(query).get("page"));
      const all = Object.entries(server.databases).map(([id, name]) => database({ id: Number(id), name }));
      return Promise.resolve(jsonResponse(200, { items: all.slice((page - 1) * 100, page * 100), page, pageSize: 100, total: all.length }));
    }
    if (path === "/api/v1/integration-clients") {
      return Promise.resolve(jsonResponse(200, { items: keys, page: 1, pageSize: 20, total: keys.length }));
    }
    const one = /^\/api\/v1\/databases\/(\d+)$/.exec(path);
    if (one) {
      const id = Number(one[1]);
      return Promise.resolve(id in server.databases ? jsonResponse(200, database({ id, name: server.databases[id] })) : jsonResponse(404, {}));
    }
    return Promise.resolve(fresh === 404 ? jsonResponse(404, {}) : jsonResponse(200, fresh ?? keys[0]));
  });
  vi.stubGlobal("fetch", fetchMock);
  return Object.assign(server, { fetchMock });
}

const reach = (scope: HTMLElement, name: "Sees" | "Changes") => within(scope).getByRole("radiogroup", { name });
const pickerOf = (scope: HTMLElement, name: "Databases it sees" | "Databases it changes") => within(scope).getByRole("combobox", { name });

/** The pills of a multi-select: what is chosen, by name. */
const chosen = (scope: HTMLElement, name: "Databases it sees" | "Databases it changes") => {
  const root = pickerOf(scope, name).closest(".mantine-MultiSelect-root")!;
  return [...root.querySelectorAll(".mantine-Pill-root")].map((pill) => pill.textContent);
};

async function options(user: User, picker: HTMLElement) {
  await user.click(picker);
  const list = document.getElementById(picker.getAttribute("aria-controls")!)!;
  return within(list).queryAllByRole("option").map((option) => option.textContent);
}

async function pick(user: User, picker: HTMLElement, name: string) {
  await user.click(picker);
  const list = document.getElementById(picker.getAttribute("aria-controls")!)!;
  await user.click(await within(list).findByRole("option", { name }));
  await user.keyboard("{Escape}");
}

async function openEdit(user: User, name = "agent") {
  await user.click(await screen.findByRole("button", { name: `Edit access of the API key ${name}` }));
  return screen.findByRole("dialog", { name: `Access of the API key “${name}”` });
}

const save = (user: User, dialog: HTMLElement) => user.click(within(dialog).getByRole("button", { name: "Save" }));

const createForm = () => screen.getByRole("button", { name: "Add client" }).closest("form")!;

/** A save whose answer the test gives when it likes. */
function holdSaves(server: ReturnType<typeof serve>) {
  const held: { answer: (response: Response) => void } = { answer: () => undefined };
  const plain = server.fetchMock.getMockImplementation()!;
  server.fetchMock.mockImplementation((url: string, init?: RequestInit) =>
    init?.method === "PUT" ? new Promise<Response>((resolve) => (held.answer = resolve)) : plain(url, init),
  );
  return held;
}

describe("what a key sees and changes", () => {
  beforeEach(() => {
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("the list sums it up in one column, and only a live key can be edited", async () => {
    const server = serve({
      keys: [
        key({ id: 1, name: "everything", seesAll: true, seesDatabaseIds: [], changesAll: true, changesDatabaseIds: [] }),
        key({ id: 2, name: "some", seesDatabaseIds: [1, 2, 3], changesDatabaseIds: [2] }),
        key({ id: 3, name: "writes-one", seesAll: true, seesDatabaseIds: [] }),
        key({ id: 4, name: "all-of-its-sight", changesAll: true, changesDatabaseIds: [] }),
        key({ id: 5, name: "reader", scope: "read", seesDatabaseIds: [1, 2] }),
        key({ id: 6, name: "reader-of-all", scope: "read", seesAll: true, seesDatabaseIds: [] }),
        key({ id: 7, name: "gone", revoked: true }),
        key({ id: 8, name: "blind", seesDatabaseIds: [], changesDatabaseIds: [] }),
        key({ id: 9, name: "blind-reader", scope: "read", seesDatabaseIds: [], changesDatabaseIds: [] }),
        key({ id: 10, name: "onlooker", changesDatabaseIds: [] }),
        key({ id: 11, name: "onlooker-of-all", seesAll: true, seesDatabaseIds: [], changesDatabaseIds: [] }),
      ],
    });
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("everything");

    const rowOf = (name: string) => within(screen.getByRole("table")).getByText(name).closest("tr")!;
    expect(within(screen.getByRole("table")).getByRole("columnheader", { name: "Databases" })).toBeInTheDocument();
    expect(within(rowOf("everything")).getByText("All databases")).toBeInTheDocument();
    expect(within(rowOf("some")).getByText("Sees 3, changes 1")).toBeInTheDocument();
    expect(within(rowOf("writes-one")).getByText("Sees all, changes 1")).toBeInTheDocument();
    expect(within(rowOf("all-of-its-sight")).getByText("Sees 2, changes 2")).toBeInTheDocument();
    expect(within(rowOf("reader")).getByText("Sees 2")).toBeInTheDocument();
    expect(within(rowOf("reader-of-all")).getByText("All databases")).toBeInTheDocument();
    expect(within(rowOf("blind")).getByText("Sees nothing")).toBeInTheDocument();
    expect(within(rowOf("blind-reader")).getByText("Sees nothing")).toBeInTheDocument();
    expect(within(rowOf("onlooker")).getByText("Sees 2, changes nothing")).toBeInTheDocument();
    expect(within(rowOf("onlooker-of-all")).getByText("Sees all, changes nothing")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Edit access of the API key some" })).toHaveTextContent("Edit");
    expect(screen.queryByRole("button", { name: "Edit access of the API key gone" })).not.toBeInTheDocument();
    // The column counts; no name is needed for it.
    expect(server.fetchMock.mock.calls.some(([url]) => url.startsWith("/api/v1/databases"))).toBe(false);
  });

  test("a new key is made for the chosen databases; changes offers only those it sees", async () => {
    const server = serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("agent");
    const form = screen.getByRole("button", { name: "Add client" }).closest("form")!;

    await user.type(within(form).getByLabelText("Client name"), "new");
    await user.click(within(form).getByLabelText("Scope", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Write, with approval" }));
    await user.click(within(reach(form, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));
    expect(within(form).getByText("No database is chosen: the key sees nothing.")).toBeInTheDocument();
    expect(within(form).getByText(/A database that the key does not see is left out/)).toHaveTextContent(
      "One exception: if the key tries to create a database under the name of a hidden one, it is told that the name is taken.",
    );
    expect(within(form).getByText("Classifications and owners stay visible to the key as whole lists.")).toBeInTheDocument();
    expect(within(form).getByText("A database the key creates itself is added to its lists.")).toBeInTheDocument();

    await pick(user, pickerOf(form, "Databases it sees"), "billing");
    await pick(user, pickerOf(form, "Databases it sees"), "dwh");
    await user.click(within(reach(form, "Changes")).getByRole("radio", { name: "Only the chosen databases" }));
    expect(within(form).getByText("No database is chosen: the key changes nothing.")).toBeInTheDocument();
    expect(await options(user, pickerOf(form, "Databases it changes"))).toEqual(["billing", "dwh"]);
    await user.keyboard("{Escape}");
    await pick(user, pickerOf(form, "Databases it changes"), "dwh");
    await user.click(within(form).getByRole("button", { name: "Add client" }));

    await screen.findByText("API key for “new” — shown only once");
    expect(server.writes).toEqual([
      {
        method: "POST",
        url: "/api/v1/integration-clients",
        body: { name: "new", scope: "write", seesAll: false, seesDatabaseIds: [1, 3], changesAll: false, changesDatabaseIds: [3] },
      },
    ]);
    // The form starts anew, with nothing limited.
    expect(within(reach(form, "Sees")).getByRole("radio", { name: "All databases, new ones too" })).toBeChecked();
  });

  test("Enter in the search of databases creates no key", async () => {
    const server = serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("agent");
    const form = screen.getByRole("button", { name: "Add client" }).closest("form")!;

    await user.type(within(form).getByLabelText("Client name"), "new");
    await user.click(within(reach(form, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));
    await user.type(pickerOf(form, "Databases it sees"), "nothing like it{Enter}");

    expect(await screen.findByText("No matching database")).toBeInTheDocument();
    expect(server.writes).toEqual([]);
  });

  test("a database taken off what the key sees is taken off what it changes, and the edit is saved at the revision read", async () => {
    const server = serve({ keys: [key({ changesDatabaseIds: [1, 2] })] });
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm"]));
    expect(within(dialog).getByText("Applies from the key's next request. The key stays the same.")).toBeInTheDocument();
    expect(within(dialog).getByText("What the key has already suggested still waits for a decision.")).toBeInTheDocument();
    // Said of a key that exists: the create form has neither sentence.
    expect(screen.getAllByText("What the key has already suggested still waits for a decision.")).toHaveLength(1);

    await user.click(pickerOf(dialog, "Databases it sees"));
    await user.keyboard("{Escape}{Backspace}");
    expect(chosen(dialog, "Databases it sees")).toEqual(["billing"]);
    expect(chosen(dialog, "Databases it changes")).toEqual(["billing"]);
    await save(user, dialog);

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(server.writes).toEqual([
      {
        method: "PUT",
        url: "/api/v1/integration-clients/1/access",
        body: { scope: "write", seesAll: false, seesDatabaseIds: [1], changesAll: false, changesDatabaseIds: [1], revision: 3 },
      },
    ]);
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "Access saved", color: "teal" }));
  });

  test("a database added to Sees does not come back into Changes from an older choice", async () => {
    const server = serve({ keys: [key({ seesAll: true, seesDatabaseIds: [], changesDatabaseIds: [3] })] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it changes")).toEqual(["dwh"]));

    await user.click(within(reach(dialog, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));
    expect(within(dialog).getByText("No database is chosen: the key changes nothing.")).toBeInTheDocument();
    await pick(user, pickerOf(dialog, "Databases it sees"), "crm");
    await pick(user, pickerOf(dialog, "Databases it sees"), "dwh");

    expect(chosen(dialog, "Databases it changes")).toEqual([]);
    expect(within(dialog).getByText("No database is chosen: the key changes nothing.")).toBeInTheDocument();
    await save(user, dialog);
    await waitFor(() => expect(server.writes).toHaveLength(1));
    expect(server.writes[0].body).toMatchObject({ seesDatabaseIds: [2, 3], changesAll: false, changesDatabaseIds: [] });
  });

  test("a read key shows no Changes, and its stored list goes back as it was", async () => {
    const server = serve({ keys: [key({ scope: "read" })] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);

    expect(within(dialog).queryByRole("radiogroup", { name: "Changes" })).not.toBeInTheDocument();
    expect(within(dialog).queryByRole("combobox", { name: "Databases it changes" })).not.toBeInTheDocument();
    expect(within(dialog).queryByText("A database the key creates itself is added to its lists.")).not.toBeInTheDocument();
    // A key that only reads creates nothing, so no taken name can tell it of a hidden database.
    expect(within(dialog).getByText(/A database that the key does not see is left out/)).not.toHaveTextContent("One exception");
    await save(user, dialog);

    await waitFor(() => expect(server.writes).toHaveLength(1));
    expect(server.writes[0].body).toEqual({
      scope: "read",
      seesAll: false,
      seesDatabaseIds: [1, 2],
      changesAll: false,
      changesDatabaseIds: [2],
      revision: 3,
    });
  });

  test("an emptied list is sent as an empty chosen one", async () => {
    const server = serve({ keys: [key({ seesDatabaseIds: [1], changesDatabaseIds: [1] })] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);

    await user.click(pickerOf(dialog, "Databases it sees"));
    await user.keyboard("{Escape}{Backspace}");
    expect(within(dialog).getByText("No database is chosen: the key sees nothing.")).toBeInTheDocument();
    expect(within(dialog).getByText("No database is chosen: the key changes nothing.")).toBeInTheDocument();
    await save(user, dialog);

    await waitFor(() => expect(server.writes).toHaveLength(1));
    expect(server.writes[0].body).toMatchObject({ seesAll: false, seesDatabaseIds: [], changesAll: false, changesDatabaseIds: [] });
  });

  test("a chosen database beyond the first page of databases is named", async () => {
    const many = Object.fromEntries(Array.from({ length: 130 }, (_, index) => [index + 1, `db-${index + 1}`]));
    serve({ keys: [key({ seesDatabaseIds: [125], changesDatabaseIds: [125] })], databases: many });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);

    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["db-125"]));
    await user.type(pickerOf(dialog, "Databases it sees"), "db-130");
    expect(await screen.findByRole("option", { name: "db-130" })).toBeInTheDocument();
  });

  test("a long name wraps in the dropdown, and a chosen one carries it as its title", async () => {
    const long = "warehouse-of-the-finance-department-production-europe";
    serve({ keys: [key({ seesDatabaseIds: [1], changesDatabaseIds: [] })], databases: { 1: long } });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual([long]));

    expect(within(dialog).getByTitle(long)).toHaveTextContent(long);
    await user.click(pickerOf(dialog, "Databases it sees"));
    expect(await screen.findByRole("option", { name: long })).toHaveStyle({ overflowWrap: "anywhere" });
  });

  test("where the databases cannot be read, a chosen one is shown by its number and can still be saved", async () => {
    const server = serve();
    const answer = server.fetchMock.getMockImplementation()!;
    server.fetchMock.mockImplementation((url: string, init?: RequestInit) =>
      url.startsWith("/api/v1/databases") ? Promise.resolve(jsonResponse(500, { title: "Boom", status: 500 })) : answer(url, init),
    );
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);

    expect(await within(dialog).findByText("Failed to load databases")).toBeInTheDocument();
    expect(chosen(dialog, "Databases it sees")).toEqual(["Database #1", "Database #2"]);
    await save(user, dialog);
    await waitFor(() => expect(server.writes).toHaveLength(1));
    expect(server.writes[0].body).toMatchObject({ seesDatabaseIds: [1, 2] });
  });

  test("a key that changed meanwhile is loaded into the dialog and said so; nothing is saved by itself", async () => {
    const fresh = key({ scope: "trusted", seesDatabaseIds: [1, 2, 3], changesDatabaseIds: [2, 3], accessRevision: 4 });
    const server = serve({ answers: [{ status: 409, body: CHANGED }], fresh });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await save(user, dialog);

    expect(await within(dialog).findByText(/changed meanwhile\. The form now shows it as it is/)).toBeInTheDocument();
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm", "dwh"]));
    expect(chosen(dialog, "Databases it changes")).toEqual(["crm", "dwh"]);
    expect(within(dialog).getByLabelText("Scope", { selector: "input" })).toHaveValue("Write, without approval");
    expect(server.writes).toHaveLength(1);
    // Anything may have changed: the message is above the first field, and the person starts there.
    const top = within(dialog).getByLabelText("Scope", { selector: "input" });
    await waitFor(() => expect(top).toHaveFocus());
    expect(within(dialog).getByRole("alert").compareDocumentPosition(top) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    // It does not go with a change of a field, which would move everything under the pointer.
    await user.click(within(reach(dialog, "Sees")).getByRole("radio", { name: "All databases, new ones too" }));
    expect(within(dialog).getByRole("alert")).toBeInTheDocument();
    await user.click(within(reach(dialog, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));

    await save(user, dialog);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(server.writes[1].body).toMatchObject({ scope: "trusted", seesDatabaseIds: [1, 2, 3], revision: 4 });
  });

  test("a changed key that cannot be loaded says so, and the next save still names the old revision", async () => {
    const server = serve({ answers: [{ status: 409, body: CHANGED }, { status: 409, body: CHANGED }] });
    const answer = server.fetchMock.getMockImplementation()!;
    server.fetchMock.mockImplementation((url: string, init?: RequestInit) =>
      url === "/api/v1/integration-clients/1" ? Promise.resolve(jsonResponse(500, { title: "Boom", status: 500 })) : answer(url, init),
    );
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await save(user, dialog);

    expect(await within(dialog).findByText(/it could not be loaded/)).toBeInTheDocument();
    await save(user, dialog);

    await waitFor(() => expect(server.writes).toHaveLength(2));
    expect(server.writes[1].body).toMatchObject({ revision: 3 });
  });

  test.each([
    { answer: { status: 409 }, text: "This API key has already been revoked." },
    { answer: { status: 404 }, text: "This integration client no longer exists." },
  ])("$answer.status: the key is dead, and nothing more can be saved", async ({ answer, text }) => {
    serve({ answers: [answer] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await save(user, dialog);

    expect(await within(dialog).findByText(text)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeEnabled();
  });

  test("a database deleted meanwhile: the list is loaded anew, the database is taken off, and the person saves", async () => {
    const server = serve({ answers: [{ status: 400 }] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm"]));

    delete server.databases[2];
    await save(user, dialog);

    expect(await within(dialog).findByText(/A chosen database was deleted meanwhile/)).toBeInTheDocument();
    expect(chosen(dialog, "Databases it sees")).toEqual(["billing"]);
    expect(within(dialog).getByText("No database is chosen: the key changes nothing.")).toBeInTheDocument();
    expect(server.writes).toHaveLength(1);
    await save(user, dialog);
    await waitFor(() => expect(server.writes).toHaveLength(2));
    expect(server.writes[1].body).toMatchObject({ seesDatabaseIds: [1], changesDatabaseIds: [] });
  });

  test.each([
    {
      held: ["billing"],
      text: "The access was not changed: the database “billing” is being imported or deleted. Try again in a moment. Revoking the key does not wait: it works at once.",
    },
    {
      held: ["billing", "crm"],
      text: "The access was not changed: the databases “billing”, “crm” are being imported or deleted. Try again in a moment. Revoking the key does not wait: it works at once.",
    },
    {
      held: [],
      text: "The access was not changed: a database on the list was being imported or deleted. Try again in a moment. Revoking the key does not wait: it works at once.",
    },
  ])("databases held ($held): the key is not taken for revoked, and the form as typed is saved again", async ({ held, text }) => {
    const server = serve({ answers: [{ status: 409, body: busy(held) }] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm"]));
    await pick(user, pickerOf(dialog, "Databases it sees"), "dwh");
    await save(user, dialog);

    expect(await within(dialog).findByText(text)).toBeInTheDocument();
    expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm", "dwh"]);
    await save(user, dialog);
    await waitFor(() => expect(server.writes).toHaveLength(2));
    expect(server.writes[1].body).toEqual(server.writes[0].body);
    expect(server.writes[1].body).toMatchObject({ seesDatabaseIds: [1, 2, 3], revision: 3 });
  });

  test.each([
    { held: ["crm"], text: "The key was not created: the database “crm” is being imported or deleted. Try again in a moment." },
    { held: [], text: "The key was not created: a database on the list was being imported or deleted. Try again in a moment." },
  ])("a new key for databases held ($held) keeps the form and can be added again", async ({ held, text }) => {
    const server = serve({ answers: [{ status: 409, body: busy(held) }] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("agent");
    const form = createForm();
    await user.type(within(form).getByLabelText("Client name"), "new");
    await user.click(within(reach(form, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));
    await pick(user, pickerOf(form, "Databases it sees"), "crm");
    await user.click(within(form).getByRole("button", { name: "Add client" }));

    expect(await screen.findByText(text)).toBeInTheDocument();
    expect(within(form).getByLabelText("Client name")).toHaveValue("new");
    expect(chosen(form, "Databases it sees")).toEqual(["crm"]);
    await user.click(within(form).getByRole("button", { name: "Add client" }));
    await screen.findByText("API key for “new” — shown only once");
    expect(server.writes[1].body).toEqual(server.writes[0].body);
  });

  test.each([
    { status: 400, text: "The server refused this choice. Check it and try again." },
    { status: 403, text: "You do not have permission to manage integration clients." },
    { status: 500, text: "Save failed (500)" },
  ])("$status with nothing to take off keeps the choice and says why", async ({ status, text }) => {
    serve({ answers: [{ status }] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm"]));
    await save(user, dialog);

    expect(await within(dialog).findByText(text)).toBeInTheDocument();
    // Nothing in the form changed: the message is by the buttons, after the fields.
    const first = within(dialog).getByLabelText("Scope", { selector: "input" });
    expect(within(dialog).getByRole("alert").compareDocumentPosition(first) & Node.DOCUMENT_POSITION_PRECEDING).toBeTruthy();
    expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm"]);
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeEnabled();
  });

  test.each([
    { read: "read again", databasesFail: false },
    { read: "not read again", databasesFail: true },
  ])("a refused new key with a chosen list, the databases $read, is not blamed on its name alone", async ({ databasesFail }) => {
    const server = serve({ answers: [{ status: 400 }] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("agent");
    const form = createForm();
    await user.type(within(form).getByLabelText("Client name"), "new");
    await user.click(within(reach(form, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));
    await pick(user, pickerOf(form, "Databases it sees"), "crm");
    if (databasesFail) {
      const answer = server.fetchMock.getMockImplementation()!;
      server.fetchMock.mockImplementation((url: string, init?: RequestInit) =>
        url.startsWith("/api/v1/databases") ? Promise.resolve(jsonResponse(500, {})) : answer(url, init),
      );
    }

    await user.click(within(form).getByRole("button", { name: "Add client" }));

    expect(await screen.findByText(/The key was not created\. Check the name .* and the chosen databases\./)).toBeInTheDocument();
    expect(chosen(form, "Databases it sees")).toEqual(["crm"]);
  });

  test("a new key with a database deleted meanwhile is not created until the person says so again", async () => {
    const server = serve({ answers: [{ status: 400 }] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("agent");
    const form = screen.getByRole("button", { name: "Add client" }).closest("form")!;
    await user.type(within(form).getByLabelText("Client name"), "new");
    await user.click(within(reach(form, "Sees")).getByRole("radio", { name: "Only the chosen databases" }));
    await pick(user, pickerOf(form, "Databases it sees"), "crm");
    await pick(user, pickerOf(form, "Databases it sees"), "dwh");

    delete server.databases[2];
    await user.click(within(form).getByRole("button", { name: "Add client" }));

    expect(await within(form.parentElement!).findByText(/A chosen database was deleted meanwhile/)).toBeInTheDocument();
    expect(chosen(form, "Databases it sees")).toEqual(["dwh"]);
    expect(within(form).getByLabelText("Client name")).toHaveValue("new");
    expect(server.writes).toHaveLength(1);
  });

  test("raising a read key shows what it may then change before anything is saved", async () => {
    const server = serve({ keys: [key({ scope: "read" })] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);

    await user.click(within(dialog).getByLabelText("Scope", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Write, with approval" }));

    expect(within(reach(dialog, "Changes")).getByRole("radio", { name: "Only the chosen databases" })).toBeChecked();
    await waitFor(() => expect(chosen(dialog, "Databases it changes")).toEqual(["crm"]));
    expect(server.writes).toEqual([]);
  });

  test("a list holds 1,000 databases, says so, and takes no more", { timeout: 30_000 }, async () => {
    const many = Object.fromEntries(Array.from({ length: 1001 }, (_, index) => [index + 1, `db-${index + 1}`]));
    const full = Array.from({ length: 1000 }, (_, index) => index + 1);
    serve({ keys: [key({ seesDatabaseIds: full, changesAll: true, changesDatabaseIds: [] })], databases: many });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await user.click(await screen.findByRole("button", { name: "Edit access of the API key agent" }));
    // Found by their words, not by role: a role query over a thousand chosen names takes seconds.
    expect(await screen.findByText("A list names at most 1000 databases.")).toBeInTheDocument();
    const picker = document.querySelector<HTMLInputElement>('[role="dialog"] .mantine-MultiSelect-root input:not([type="hidden"])')!;
    const pills = () => picker.closest(".mantine-MultiSelect-root")!.querySelectorAll(".mantine-Pill-root");
    await waitFor(() => expect(pills()[999]).toHaveTextContent("db-1000"), { timeout: 20_000 });

    fireEvent.click(picker);
    fireEvent.change(picker, { target: { value: "db-1001" } });
    fireEvent.click(await screen.findByText("db-1001"));

    expect(pills()).toHaveLength(1000);
  });

  test("the dropdown draws 100 databases at once; typing finds the rest", async () => {
    const many = Object.fromEntries(Array.from({ length: 130 }, (_, index) => [index + 1, `db-${index + 1}`]));
    serve({ keys: [key({ seesDatabaseIds: [1], changesDatabaseIds: [] })], databases: many });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["db-1"]));

    expect(await options(user, pickerOf(dialog, "Databases it sees"))).toHaveLength(100);
  });

  test.each([
    { how: "the save says it is revoked", answer: { status: 409 }, fresh: undefined, text: "This API key has already been revoked." },
    { how: "the save says it is gone", answer: { status: 404 }, fresh: undefined, text: "This integration client no longer exists." },
    {
      how: "it is read revoked",
      answer: { status: 409, body: CHANGED },
      fresh: key({ id: 9, name: "new", revoked: true }),
      text: "This API key has already been revoked.",
    },
    { how: "it cannot be found any more", answer: { status: 409, body: CHANGED }, fresh: 404 as const, text: "This integration client no longer exists." },
  ])("a key that is dead ($how) loses its one-time key and saves no more", async ({ answer, fresh, text }) => {
    const server = serve({ keys: [key(), key({ id: 9, name: "new" })], fresh });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("agent");
    await user.type(within(createForm()).getByLabelText("Client name"), "new{Enter}");
    await screen.findByText("API key for “new” — shown only once");

    server.answers.push(answer);
    const dialog = await openEdit(user, "new");
    await save(user, dialog);

    expect(await within(dialog).findByText(text)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();
    expect(screen.queryByText("API key for “new” — shown only once")).not.toBeInTheDocument();
  });

  test("the dialog cannot be closed while it saves", async () => {
    const server = serve();
    const held = holdSaves(server);
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await openEdit(user);
    await user.keyboard("{Escape}");
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

    const dialog = await openEdit(user);
    await save(user, dialog);
    await user.keyboard("{Escape}");
    await user.click(within(dialog).getByRole("button", { name: "Close" }));

    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeDisabled();
    await act(async () => held.answer(new Response(null, { status: 204 })));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test.each([
    { status: 500, button: "Save" },
    { status: 404, button: "Cancel" },
  ])("after a $status the focus that the waiting button lost goes to $button", async ({ status, button }) => {
    const server = serve();
    const held = holdSaves(server);
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await save(user, dialog);
    // A browser takes the focus from a button that is disabled. This DOM does not, and will not blur a disabled one either.
    const waiting = document.activeElement as HTMLButtonElement;
    act(() => {
      waiting.disabled = false;
      waiting.blur();
      waiting.disabled = true;
    });
    expect(document.body).toHaveFocus();

    await act(async () => held.answer(jsonResponse(status, {})));

    await waitFor(() => expect(within(dialog).getByRole("button", { name: button })).toHaveFocus());
  });

  test.each(["Cancel", "Save"])("after %s the focus goes back to the Edit button", async (button) => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);

    await user.click(within(dialog).getByRole("button", { name: button }));

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.getByRole("button", { name: "Edit access of the API key agent" })).toHaveFocus());
  });

  test("a database the key created meanwhile is named after the 409", async () => {
    const server = serve({ answers: [{ status: 409, body: CHANGED }], fresh: key({ seesDatabaseIds: [1, 2, 4], accessRevision: 4 }) });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await openEdit(user);
    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm"]));

    server.databases[4] = "made-by-the-key";
    await save(user, dialog);

    await waitFor(() => expect(chosen(dialog, "Databases it sees")).toEqual(["billing", "crm", "made-by-the-key"]));
  });

  test("another login closes the dialog and leaves it free for the next one", async () => {
    let answer!: (response: Response) => void;
    const server = serve();
    const plain = server.fetchMock.getMockImplementation()!;
    server.fetchMock.mockImplementation((url: string, init?: RequestInit) =>
      init?.method === "PUT" ? new Promise<Response>((resolve) => (answer = resolve)) : plain(url, init),
    );
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await save(user, await openEdit(user));

    const token = `header.${btoa(JSON.stringify({ sid: "another", userId: 2 }))}.signature`;
    act(() => {
      localStorage.setItem(TOKEN_KEY, token);
      window.dispatchEvent(new StorageEvent("storage", { key: TOKEN_KEY, newValue: token }));
    });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await act(async () => answer(new Response(null, { status: 204 })));
    expect(toast).not.toHaveBeenCalled();

    const dialog = await openEdit(user);
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeEnabled();
    expect(within(dialog).getByRole("button", { name: "Save" })).not.toHaveAttribute("data-loading");
  });
});
