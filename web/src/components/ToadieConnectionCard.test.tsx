import { QueryClient } from "@tanstack/react-query";
import userEvent, { type UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, test, vi } from "vitest";
import type { ToadieConnection, ToadieReading } from "../api/toadie";
import i18n from "../i18n";
import IntegrationClients from "../pages/IntegrationClients";
import { page, toadieConnection, toadieSettings } from "../test/assetFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { act, renderWithProviders, screen, waitFor, within } from "../test/render";
import { switches } from "../test/switchFixtures";
import ToadieConnectionCard from "./ToadieConnectionCard";

afterEach(async () => {
  vi.unstubAllGlobals();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

const KEY = "toadie_int_secretsecretsecretsecret";
const NEVER: Partial<ToadieConnection> = {
  baseUrl: null,
  browserUrl: null,
  hasApiKey: false,
  enabled: false,
  revision: 0,
  updatedAt: null,
  updatedByName: null,
};

/** The server's state, which a save or a test changes; `extra` routes come first. */
function setup(initial: Partial<ToadieConnection> = {}, { extra = [] as MockRoute[], reading = {} as Partial<ToadieReading> } = {}) {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  const state = { connection: toadieConnection(initial) };
  const fetchMock = mockFetch([
    ...extra,
    {
      match: "/api/v1/toadie",
      respond: () =>
        jsonResponse(200, toadieSettings(state.connection.browserUrl, { enabled: state.connection.enabled, ...reading })),
    },
    { match: "/api/v1/toadie/connection", respond: () => jsonResponse(200, state.connection) },
    relationsAnswer(() => jsonResponse(200, RELATIONS)),
    {
      method: "PUT",
      match: "/api/v1/toadie/connection",
      respond: (_url, init) => {
        const sent = JSON.parse(String(init?.body)) as Record<string, unknown>;
        delete sent.apiKey;
        state.connection = { ...state.connection, ...sent, hasApiKey: true, revision: state.connection.revision + 1 };
        return jsonResponse(200, state.connection);
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const view = renderWithProviders(<ToadieConnectionCard />, { queryClient });
  return { fetchMock, state, queryClient, view, user: userEvent.setup() };
}

type Fetch = ReturnType<typeof setup>["fetchMock"];
const bodies = (fetchMock: Fetch, method: string, path: string) =>
  fetchMock.mock.calls
    .filter(([url, init]) => url === path && (init?.method ?? "GET") === method)
    .map(([, init]) => JSON.parse(String(init?.body ?? "null")) as unknown);
const saves = (fetchMock: Fetch) => bodies(fetchMock, "PUT", "/api/v1/toadie/connection");
const tests = (fetchMock: Fetch) => bodies(fetchMock, "POST", "/api/v1/toadie/connection-test");
const relationsAnswer = (respond: MockRoute["respond"]): MockRoute => ({ match: "/api/v1/toadie/relations", respond });
const RELATIONS = {
  items: [
    { relation: "uses", count: 412 },
    { relation: "consumes_datasets", count: 87 },
    { relation: "stored_in", count: 1 },
  ],
};
const testAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "POST", match: "/api/v1/toadie/connection-test", respond });
const saveAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "PUT", match: "/api/v1/toadie/connection", respond });

async function open(user: UserEvent, button = "Edit connection") {
  await user.click(await screen.findByRole("button", { name: button }));
  const dialog = await screen.findByRole("dialog", { name: "Connection to Toadie" });
  const inside = within(dialog);
  return {
    dialog,
    server: () => inside.getByRole("textbox", { name: "Server address" }),
    browser: () => inside.getByRole("textbox", { name: "Address for links" }),
    key: () => inside.getByLabelText(/^API key/, { selector: "input" }),
    seconds: () => inside.getByRole("textbox", { name: "Read every (seconds)" }),
    read: () => inside.getByRole("switch", { name: "Read Toadie" }),
    test: () => inside.getByRole("button", { name: "Test connection" }),
    save: () => inside.getByRole("button", { name: "Save" }),
    cancel: () => inside.getByRole("button", { name: "Cancel" }),
    relations: () => inside.getByRole("combobox", { name: "Relations that mean use" }),
    inside,
  };
}

async function retype(user: UserEvent, field: HTMLElement, text: string) {
  await user.clear(field);
  if (text !== "") await user.type(field, text);
}

/** Nothing of the client holds the key: neither a query, nor a mutation's variables or answer. */
function cached(queryClient: QueryClient): string {
  return JSON.stringify([
    queryClient.getQueryCache().getAll().map((query) => query.state.data),
    queryClient.getMutationCache().getAll().map((mutation) => [mutation.state.variables, mutation.state.data]),
  ]);
}

describe("The connection to Toadie", () => {
  test("is asked for by an administrator only", async () => {
    const fetchMock = mockFetch([{ match: "/api/v1/toadie", respond: () => jsonResponse(200, toadieSettings(null)) }]);
    vi.stubGlobal("fetch", fetchMock);
    const { container } = renderWithProviders(<ToadieConnectionCard />);
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    expect(container.querySelector("h3")).toBeNull();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  test("that was never set up says what it is for, and offers to connect", async () => {
    setup(NEVER);
    expect(await screen.findByRole("button", { name: "Connect Toadie" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 3, name: "Reading Toadie" })).toBeInTheDocument();
    expect(screen.getByText(/^Once connected, Hypatia reads Toadie/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Read now" })).not.toBeInTheDocument();
  });

  test("that is switched off is still there", async () => {
    setup({ enabled: false });
    expect(await screen.findByText("Reading Toadie is switched off.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Edit connection" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Read now" })).not.toBeInTheDocument();
  });

  test("that reads shows the state of reading and Read now", async () => {
    setup({});
    expect(await screen.findByRole("button", { name: "Read now" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Edit connection" })).toBeInTheDocument();
  });

  test("whose key cannot be read says so on the card and in the form, and asks for it", async () => {
    const { user } = setup({ apiKeyUnreadable: true });
    expect(await screen.findByRole("alert")).toHaveTextContent("The stored API key cannot be read");
    const form = await open(user);
    expect(within(form.dialog).getByRole("alert")).toHaveTextContent("Nothing is read from Toadie until the key is entered again.");
    expect(form.key()).toHaveAccessibleDescription("The stored key can no longer be read. Enter it again.");
    expect(form.key()).toBeRequired();
    expect(form.save()).toBeDisabled();
    await user.type(form.key(), KEY);
    expect(form.save()).toBeEnabled();
  });

  test("is set up: the switch waits for an address and a key, the save reads again, and the key is nowhere afterwards", async () => {
    const { fetchMock, user, queryClient } = setup(NEVER);
    const invalidate = vi.spyOn(queryClient, "invalidateQueries");
    const form = await open(user, "Connect Toadie");
    expect(form.read()).toBeDisabled();
    expect(form.read()).not.toBeChecked();
    expect(form.test()).toBeDisabled();
    await user.type(form.server(), "https://toadie.internal");
    await user.type(form.browser(), "https://toadie.example.test");
    expect(form.save()).toBeDisabled();
    await user.type(form.key(), KEY);
    expect(form.read()).toBeChecked();
    await user.click(form.save());

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toEqual([
      {
        baseUrl: "https://toadie.internal",
        browserUrl: "https://toadie.example.test",
        apiKey: KEY,
        enabled: true,
        refreshSeconds: 300,
        usageRelations: ["uses", "produces_datasets", "consumes_datasets"],
        revision: 0,
      },
    ]);
    expect(invalidate.mock.calls.map(([filters]) => filters?.queryKey)).toEqual(
      expect.arrayContaining([["toadie"], ["assets"], ["toadieEntities"]]),
    );
    // The same button, now under its other words, has the keyboard back.
    const edit = await screen.findByRole("button", { name: "Edit connection" });
    await waitFor(() => expect(edit).toHaveFocus());
    expect(document.body.innerHTML).not.toContain(KEY);
    await waitFor(() => expect(cached(queryClient)).not.toContain(KEY));
  });

  test("a typed key is gone once the dialog is cancelled", async () => {
    const { user, queryClient } = setup({}, { extra: [testAnswers({ status: 200, body: { ok: true, problem: null } })] });
    const form = await open(user);
    await user.type(form.key(), KEY);
    await user.click(form.test());
    await within(form.dialog).findByText("The connection works");
    await user.click(form.cancel());
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.getByRole("button", { name: "Edit connection" })).toHaveFocus());
    expect(document.body.innerHTML).not.toContain(KEY);
    await waitFor(() => expect(queryClient.getMutationCache().getAll()).toHaveLength(0));
    expect(cached(queryClient)).not.toContain(KEY);
    expect((await open(user)).key()).toHaveValue("");
  });

  test("another server address requires the key and says why; the stored address lifts that", async () => {
    const { fetchMock, user } = setup();
    const form = await open(user);
    expect(form.key()).not.toBeRequired();
    expect(form.key()).toHaveAccessibleDescription("Leave blank to keep the stored key.");
    await retype(user, form.server(), "https://other.internal");
    expect(form.key()).toBeRequired();
    expect(form.key()).toHaveAccessibleDescription(/The server address changed, so enter the key again/);
    expect(form.save()).toBeDisabled();
    expect(form.test()).toBeDisabled();
    await retype(user, form.server(), "https://TOADIE.internal/");
    expect(form.key()).not.toBeRequired();
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(1));
    expect(saves(fetchMock)[0]).not.toHaveProperty("apiKey");
  });

  test("an address that is taken away needs the switch turned off", async () => {
    const { fetchMock, user } = setup();
    const form = await open(user);
    await retype(user, form.server(), "");
    expect(form.save()).toBeDisabled();
    expect(within(form.dialog).getByText(/Turn it off to save without one/)).toBeInTheDocument();
    await user.click(form.read());
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(1));
    expect(saves(fetchMock)[0]).toMatchObject({ baseUrl: null, enabled: false });
  });

  test("an interval below what is taken is said at the field", async () => {
    const { user } = setup();
    const form = await open(user);
    await retype(user, form.seconds(), "5");
    await user.tab();
    expect(form.seconds()).toHaveValue("5");
    expect(within(form.dialog).getByText("Enter a whole number from 60 to 3600.")).toBeInTheDocument();
    expect(form.save()).toBeDisabled();
  });

  test.each([
    [{ ok: true, problem: null }, "The connection works", /accepted the key\. Nothing was saved/],
    [{ ok: false, problem: "AUTHENTICATION_FAILED" }, "The connection does not work", /Toadie refused Hypatia's key/],
  ])("a test says %j in words, saves nothing, and goes when what was tried changes", async (body, title, words) => {
    const { fetchMock, user } = setup({}, { extra: [testAnswers({ status: 200, body })] });
    const form = await open(user);
    await user.click(form.test());
    const region = within(form.dialog).getByRole("status");
    await waitFor(() => expect(region).toHaveTextContent(title));
    expect(region).toHaveTextContent(words);
    expect(tests(fetchMock)).toEqual([{ baseUrl: "https://toadie.internal" }]);
    expect(saves(fetchMock)).toHaveLength(0);
    // Another interval is not another connection.
    await retype(user, form.seconds(), "600");
    expect(region).toHaveTextContent(title);
    await user.type(form.key(), "x");
    expect(region).toBeEmptyDOMElement();
  });

  test("an address the test refuses is said at its field until the address changes", async () => {
    const { user } = setup({}, { extra: [testAnswers({ status: 400, body: { detail: "baseUrl must be an https address" } })] });
    const form = await open(user);
    await user.click(form.test());
    await waitFor(() => expect(form.server()).toHaveAccessibleDescription(/The server refused this address/));
    expect(within(form.dialog).queryByRole("alert")).not.toBeInTheDocument();
    await user.type(form.server(), "/a");
    expect(form.server()).not.toHaveAccessibleDescription(/The server refused this address/);
  });

  test("a refused test that does not say when to come back says that one is running", async () => {
    const { user } = setup({}, { extra: [testAnswers({ status: 429, body: {} })] });
    const form = await open(user);
    await user.click(form.test());
    expect(await within(form.dialog).findByRole("alert")).toHaveTextContent("Another connection test is running.");
  });

  test.each([
    ["en", "1", "Edit connection", "Connection to Toadie", "Test connection", "Try again in 1 second."],
    ["en", "42", "Edit connection", "Connection to Toadie", "Test connection", "Try again in 42 seconds."],
    ["pl", "42", "Edytuj połączenie", "Połączenie z Toadie", "Testuj połączenie", "Spróbuj ponownie za 42 sekundy."],
  ])("a refused test that says when to come back says how long to wait (%s, %s s)", async (language, seconds, edit, title, button, words) => {
    await i18n.changeLanguage(language);
    const answer = () => new Response("{}", { status: 429, headers: { "Retry-After": seconds } });
    const { user } = setup({}, { extra: [testAnswers(answer)] });
    await user.click(await screen.findByRole("button", { name: edit }));
    const dialog = await screen.findByRole("dialog", { name: title });
    await user.click(within(dialog).getByRole("button", { name: button }));
    const alert = await within(dialog).findByRole("alert");
    expect(alert).toHaveTextContent(words);
  });

  test("the key's field asks a browser not to fill in the person's own password", async () => {
    const { user } = setup();
    const form = await open(user);
    expect(form.key()).toHaveAttribute("autocomplete", "new-password");
  });

  test("an answer from before the save that arrives after it does not come back", async () => {
    let holding = false;
    let release: (() => void) | undefined;
    // Every read answers with what there was before the save.
    const { user, queryClient } = setup(
      {},
      {
        extra: [
          {
            match: "/api/v1/toadie/connection",
            respond: () => {
              const answer = jsonResponse(200, toadieConnection());
              if (!holding) return answer;
              return new Promise<Response>((resolve) => {
                release = () => resolve(answer);
              });
            },
          },
        ],
      },
    );
    const form = await open(user);
    await retype(user, form.seconds(), "600");
    // A reading again that is under way when the save is made.
    holding = true;
    void queryClient.invalidateQueries({ queryKey: ["toadieConnection"] });
    await waitFor(() => expect(release).toBeDefined());
    await user.click(form.save());
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await act(async () => release?.());

    expect(queryClient.getQueryData(["toadieConnection"])).toMatchObject({ revision: 5, refreshSeconds: 600 });
  });

  test.each([
    [400, { detail: "baseUrl must be an https address" }, "The server refused this address."],
    [400, { detail: "apiKey is required for a new server address" }, "Enter the key: there is no stored one"],
    [409, { type: "urn:hypatia:database-busy", databases: [] }, "What was just read from Toadie is being saved"],
    [403, {}, "Only an administrator can do this."],
    [500, {}, "Save failed (500)"],
  ])("a refused save (%i %j) is said in words, and the form stays", async (status, body, words) => {
    const { user } = setup({}, { extra: [saveAnswers({ status, body })] });
    const form = await open(user);
    await retype(user, form.seconds(), "600");
    await user.click(form.save());
    expect(await within(form.dialog).findByText(words, { exact: false })).toBeInTheDocument();
    expect(form.seconds()).toHaveValue("600");
    expect(form.dialog).not.toHaveTextContent("must be an https");
  });

  test("a save somebody else was quicker with keeps what was typed and offers their values", async () => {
    let refused = false;
    const { fetchMock, state, user } = setup(
      {},
      {
        extra: [
          saveAnswers((_url, init) => {
            if (refused) return jsonResponse(200, toadieConnection({ ...state.connection, revision: 6 }));
            refused = true;
            state.connection = toadieConnection({ revision: 5, browserUrl: "https://links.example.test", refreshSeconds: 900 });
            expect(JSON.parse(String(init?.body))).toMatchObject({ revision: 4 });
            return jsonResponse(409, { type: "urn:hypatia:toadie-connection-changed" });
          }),
        ],
      },
    );
    const form = await open(user);
    await retype(user, form.seconds(), "600");
    await user.click(form.save());
    expect(await within(form.dialog).findByText("Somebody else saved the connection meanwhile")).toBeInTheDocument();
    expect(form.seconds()).toHaveValue("600");
    const load = form.inside.getByRole("button", { name: "Load the latest version" });
    await waitFor(() => expect(load).toHaveFocus());
    await user.click(load);

    await waitFor(() => expect(form.browser()).toHaveValue("https://links.example.test"));
    expect(form.seconds()).toHaveValue("600");
    expect(form.dialog).toHaveTextContent("Read every (seconds): 900");
    await waitFor(() => expect(form.server()).toHaveFocus());
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(2));
    expect(saves(fetchMock)[1]).toMatchObject({ revision: 5, refreshSeconds: 600, browserUrl: "https://links.example.test" });
  });

  test("offers the relations of the copy with how often each occurs; any name can be typed, and `Uses` is not `uses`", async () => {
    const { fetchMock, user } = setup({ usageRelations: ["uses"] });
    const asked = () => fetchMock.mock.calls.filter(([url]) => url === "/api/v1/toadie/relations");
    await screen.findByRole("button", { name: "Edit connection" });
    expect(asked()).toHaveLength(0);
    const form = await open(user);
    expect(form.relations()).toHaveAccessibleDescription(/counts as using it/);
    await user.click(form.relations());
    // What is chosen already is not offered again.
    expect(await screen.findByRole("option", { name: /^consumes_\s?datasets 87 links$/ })).toBeInTheDocument();
    expect(screen.getByRole("option", { name: /^stored_\s?in 1 link$/ })).toBeInTheDocument();
    expect(screen.queryByRole("option", { name: /^uses / })).not.toBeInTheDocument();
    await user.click(screen.getByRole("option", { name: /^stored_\s?in 1 link$/ }));
    await user.type(form.relations(), "Uses{Enter}");
    // A name that the copy does not have, left in the field: the click on Save takes it in.
    await user.type(form.relations(), "reads");
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(1));
    expect(saves(fetchMock)[0]).toMatchObject({ usageRelations: ["uses", "stored_in", "Uses", "reads"] });
    expect(tests(fetchMock)).toHaveLength(0);
    expect(asked()).toHaveLength(1);
  });

  test("offers a name that differs from a chosen one only in case, and not the chosen one", async () => {
    const copy = { items: [{ relation: "uses", count: 412 }, { relation: "Uses", count: 3 }] };
    const { fetchMock, user } = setup({ usageRelations: ["uses"] }, { extra: [relationsAnswer(() => jsonResponse(200, copy))] });
    const form = await open(user);
    // Typing narrows the offer without regard to case, as every list of the app does.
    await user.type(form.relations(), "us");
    const offered = await screen.findByRole("option", { name: "Uses 3 links" });
    expect(screen.getAllByRole("option")).toHaveLength(1);
    await user.clear(form.relations());
    await user.click(offered);
    expect(screen.queryByRole("option")).not.toBeInTheDocument();
    // The tags are the names themselves.
    expect(within(form.dialog).getByText("Uses", { exact: true })).toBeInTheDocument();
    expect(form.dialog).not.toHaveTextContent("·");
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(1));
    expect(saves(fetchMock)[0]).toMatchObject({ usageRelations: ["uses", "Uses"] });
  });

  test("works without the suggestions: they are only offered", async () => {
    const { fetchMock, user } = setup({}, { extra: [relationsAnswer({ status: 500, body: {} })] });
    const form = await open(user);
    await user.click(form.relations());
    await user.keyboard("{Backspace}{Backspace}{Backspace}");
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(1));
    expect(saves(fetchMock)[0]).toMatchObject({ usageRelations: [] });
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("says what the server would refuse at the field, before saving", async () => {
    const { fetchMock, user } = setup({ usageRelations: [] });
    const form = await open(user);
    await user.type(form.relations(), "depends on{Enter}");
    expect(within(form.dialog).getByText(/^Each name is one word/)).toBeInTheDocument();
    expect(form.save()).toBeDisabled();
    await user.keyboard("{Backspace}");
    expect(form.save()).toBeEnabled();
    const many = Array.from({ length: 21 }, (_, i) => `r${i}`).join(",");
    await user.click(form.relations());
    await user.paste(many);
    expect(within(form.dialog).getByText("Choose at most 20 relations.")).toBeInTheDocument();
    expect(form.save()).toBeDisabled();
    await user.keyboard("{Backspace}");
    expect(form.save()).toBeEnabled();
    expect(saves(fetchMock)).toHaveLength(0);
  });

  test("relations that the server refuses are said at their field", async () => {
    const { user } = setup({}, { extra: [saveAnswers({ status: 400, body: { detail: "usageRelations must not name a relation twice" } })] });
    const form = await open(user);
    await user.click(form.save());
    expect(await within(form.dialog).findByText(/^The server refused these names/)).toBeInTheDocument();
    expect(form.dialog).not.toHaveTextContent("twice");
    await user.click(form.relations());
    await user.keyboard("{Backspace}");
    expect(within(form.dialog).queryByText(/^The server refused these names/)).not.toBeInTheDocument();
  });

  test("relations somebody else saved are listed and taken, unless they were changed here", async () => {
    let refused = false;
    const { fetchMock, state, user } = setup(
      {},
      {
        extra: [
          saveAnswers(() => {
            if (refused) return jsonResponse(200, toadieConnection({ ...state.connection, revision: 6 }));
            refused = true;
            state.connection = toadieConnection({ revision: 5, usageRelations: ["reads"] });
            return jsonResponse(409, { type: "urn:hypatia:toadie-connection-changed" });
          }),
        ],
      },
    );
    const form = await open(user);
    await retype(user, form.seconds(), "600");
    await user.click(form.save());
    await user.click(await within(form.dialog).findByRole("button", { name: "Load the latest version" }));
    await waitFor(() => expect(form.dialog).toHaveTextContent("Relations that mean use: reads"));
    await user.click(form.save());
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(2));
    expect(saves(fetchMock)[1]).toMatchObject({ revision: 5, refreshSeconds: 600, usageRelations: ["reads"] });
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    const { user } = setup(NEVER);
    await user.click(await screen.findByRole("button", { name: "Połącz z Toadie" }));
    const dialog = await screen.findByRole("dialog", { name: "Połączenie z Toadie" });
    expect(within(dialog).getByRole("textbox", { name: "Adres serwera" })).toBeInTheDocument();
    expect(within(dialog).getByRole("switch", { name: "Odczytuj Toadie" })).toBeDisabled();
    expect(within(dialog).getByRole("button", { name: "Testuj połączenie" })).toBeDisabled();
  });

  test("an administrator finds it on the page of integration clients, with no asset to open", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/integration-clients", respond: () => jsonResponse(200, page([])) },
        { match: "/api/v1/switches", respond: () => jsonResponse(200, switches()) },
        { match: "/api/v1/toadie", respond: () => jsonResponse(200, toadieSettings(null)) },
        { match: "/api/v1/toadie/connection", respond: () => jsonResponse(200, toadieConnection(NEVER)) },
      ]),
    );
    renderWithProviders(<IntegrationClients />);
    expect(await screen.findByRole("button", { name: "Connect Toadie" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 3, name: "Reading Toadie" })).toBeInTheDocument();
  });
});
