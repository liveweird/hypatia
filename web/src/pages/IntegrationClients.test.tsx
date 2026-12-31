import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen, waitFor, within } from "@testing-library/react";
import { notifications } from "@mantine/notifications";
import { useLocation } from "react-router-dom";
import IntegrationClients from "./IntegrationClients";
import { TOKEN_KEY, USER_ID_KEY } from "../api/session";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

// The card about reading Toadie asks for itself; it has its own tests (`ToadieConnectionCard.test.tsx`), and these count their requests.
vi.mock("../components/ToadieConnectionCard", () => ({ default: () => null }));
// So does the notice about agent access (`AgentAccessNotice.test.tsx`): here only that the page has it.
vi.mock("../components/AgentAccessNotice", () => ({ default: () => "The notice about agent access" }));

type FetchMock = ReturnType<typeof vi.fn>;

function tokenFor(familyId: string, userId: number): string {
  return `header.${btoa(JSON.stringify({ sid: familyId, userId }))}.signature`;
}

function replaceSession(familyId: string, userId: number) {
  const oldValue = localStorage.getItem(TOKEN_KEY);
  const newValue = tokenFor(familyId, userId);
  act(() => {
    localStorage.setItem(TOKEN_KEY, newValue);
    localStorage.setItem(USER_ID_KEY, String(userId));
    window.dispatchEvent(new StorageEvent("storage", { key: TOKEN_KEY, oldValue, newValue }));
  });
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((fulfil, fail) => {
    resolve = fulfil;
    reject = fail;
  });
  return { promise, resolve, reject };
}

/** A key that reaches everything, as every key made without a choice does. */
const EVERYTHING = { seesAll: true, seesDatabaseIds: [], changesAll: true, changesDatabaseIds: [], accessRevision: 0 };

/** What the create form sends beside the name and the scope while nothing is chosen. */
const ALL_DATABASES = { seesAll: true, seesDatabaseIds: [], changesAll: true, changesDatabaseIds: [] };

const CLIENTS = [
  {
    id: 1,
    name: "warehouse-sync",
    createdAt: 1_700_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: 1_700_000_100_000,
    revoked: false,
    scope: "read" as const,
    ...EVERYTHING,
  },
  {
    id: 2,
    name: "old-reporting",
    createdAt: 1_600_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: null,
    revoked: true,
    revokedAt: null,
    scope: "write" as const,
    ...EVERYTHING,
  },
];

const CREATED = {
  client: {
    id: 3,
    name: "bi-export",
    createdAt: 1_700_000_200_000,
    createdByName: "Ada Admin",
    revoked: false,
    scope: "read" as const,
    ...EVERYTHING,
  },
  apiKey: "hypatia_int_abcdefghij0123456789abcdefghij0123456789abc",
};

function LocationProbe() {
  const { pathname, search } = useLocation();
  return <div data-testid="location">{pathname}{search}</div>;
}

describe("IntegrationClients page", () => {
  let fetchMock: FetchMock;

  beforeEach(() => {
    fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  function serve({ createStatus = 201, revokeStatus = 204, items = CLIENTS as unknown[] } = {}) {
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const method = init?.method ?? "GET";
      if (method === "POST" && url.endsWith("/revoke")) {
        return Promise.resolve(
          revokeStatus === 204
            ? new Response(null, { status: 204 })
            : jsonResponse(revokeStatus, { title: "Conflict", status: revokeStatus }),
        );
      }
      if (method === "POST") {
        return Promise.resolve(
          createStatus === 201
            ? jsonResponse(201, CREATED)
            : jsonResponse(createStatus, { title: "Invalid", status: createStatus }),
        );
      }
      return Promise.resolve(
        jsonResponse(200, { items, page: 1, pageSize: 20, total: items.length }),
      );
    });
  }

  test("non-admins are redirected without fetching", async () => {
    localStorage.setItem("hypatia.auth.roles", "[]");
    serve();
    renderWithProviders(
      <>
        <IntegrationClients />
        <LocationProbe />
      </>,
      { route: "/integration-clients" },
    );

    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/"));
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("renders the paged list and offers revoke only for active keys", async () => {
    serve();
    renderWithProviders(<IntegrationClients />);

    expect(await screen.findByText("warehouse-sync")).toBeInTheDocument();
    expect(screen.getByText("The notice about agent access")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Integration clients" })).toBeInTheDocument();
    expect(screen.getByText("old-reporting")).toBeInTheDocument();
    expect(screen.getByText("Active")).toBeInTheDocument();
    expect(screen.getByText("Revoked")).toBeInTheDocument();
    expect(screen.getByText("Never used")).toBeInTheDocument();
    expect(screen.getByText("2 total")).toBeInTheDocument();
    const table = screen.getByRole("table");
    expect(within(table).getByText("Read")).toBeInTheDocument();
    expect(within(table).getByText("Write, with approval")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/integration-clients?page=1&pageSize=20",
      expect.any(Object),
    );

    // One action does not earn a menu: the button is in the row, and a revoked key has none.
    expect(screen.getByRole("button", { name: "Revoke API key for warehouse-sync" })).toHaveTextContent("Revoke");
    expect(screen.queryByRole("button", { name: /^Operations for/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Revoke API key for old-reporting" })).not.toBeInTheDocument();
  });

  test("every key, a revoked one too, leads to its waiting suggestions by an address with the key's id and nothing else", async () => {
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", JSON.stringify("APPROVED"));
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.q", JSON.stringify("orders"));
    serve();
    const user = userEvent.setup();
    renderWithProviders(
      <>
        <IntegrationClients />
        <LocationProbe />
      </>,
      { route: "/integration-clients" },
    );
    await screen.findByText("warehouse-sync");
    expect(screen.getByRole("link", { name: "Suggestions of the API key warehouse-sync" })).toHaveAttribute("href", "/suggestions?clientId=1");

    await user.click(screen.getByRole("link", { name: "Suggestions of the API key old-reporting" }));

    // The id only, never the name: a name is the API's to say. What the person remembers for that list is not touched.
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/suggestions?clientId=2"));
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.client")).toBeNull();
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.status")).toBe(JSON.stringify("APPROVED"));
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.q")).toBe(JSON.stringify("orders"));
  });

  test("remembers the page size like the other lists, and asks for it", async () => {
    localStorage.setItem("hypatia.viewSettings.integrationClients.paging", JSON.stringify({ sortField: "id", sortDir: "asc", pageSize: 40 }));
    serve();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    expect(fetchMock).toHaveBeenCalledWith("/api/v1/integration-clients?page=1&pageSize=40", expect.any(Object));
  });

  test("a page size chosen in the footer is stored for the next visit", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    await user.click(screen.getByRole("combobox", { name: "Rows per page" }));
    await user.click(await screen.findByRole("option", { name: "40 / page" }));
    await waitFor(() =>
      expect(JSON.parse(localStorage.getItem("hypatia.viewSettings.integrationClients.paging") ?? "{}")).toMatchObject({ pageSize: 40 }),
    );
  });

  test("every badge of the list has a colour of the app's vocabulary: red, orange, teal or gray", async () => {
    const all = (["read", "write", "trusted"] as const).map((scope, index) => ({ ...CLIENTS[0], id: 30 + index, name: `key-${scope}`, scope }));
    fetchMock.mockImplementation(() => Promise.resolve(jsonResponse(200, { items: [...all, CLIENTS[1]], page: 1, pageSize: 20, total: 4 })));
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("key-write");
    const colours = new Set(
      [...screen.getByRole("table").querySelectorAll(".mantine-Badge-root")].flatMap((badge) =>
        [...(badge.getAttribute("style") ?? "").matchAll(/--mantine-color-([a-z]+)-/g)].map((match) => match[1]),
      ),
    );
    expect(colours.size).toBeGreaterThan(0);
    for (const colour of colours) expect(["red", "orange", "teal", "gray"]).toContain(colour);
  });

  test("creates a client and reveals its API key only in the one-time panel", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));

    expect(await screen.findByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
    expect(screen.queryByText(CREATED.apiKey)).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Show password" }));
    expect(screen.getByText(CREATED.apiKey)).toBeInTheDocument();
    const post = fetchMock.mock.calls.find(([, init]) => (init as RequestInit | undefined)?.method === "POST");
    expect(JSON.parse((post?.[1] as RequestInit).body as string)).toEqual({ name: "bi-export", scope: "read", ...ALL_DATABASES });
  });

  test("Enter in the name creates one client with the scope Read, and does nothing while the name is empty", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    const posts = () => fetchMock.mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === "POST");

    await user.type(screen.getByLabelText("Client name"), "{Enter}");
    expect(posts()).toHaveLength(0);

    await user.type(screen.getByLabelText("Client name"), "bi-export{Enter}");

    expect(await screen.findByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
    expect(posts()).toHaveLength(1);
    expect(JSON.parse((posts()[0][1] as RequestInit).body as string)).toEqual({ name: "bi-export", scope: "read", ...ALL_DATABASES });
  });

  test.each([
    ["Write, with approval", "write"],
    ["Write, without approval", "trusted"],
  ])("creates a client with the scope %s after choosing it in the Select", async (option, scope) => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: option }));
    await user.click(screen.getByRole("button", { name: "Add client" }));

    await screen.findByText("API key for “bi-export” — shown only once");
    const post = fetchMock.mock.calls.find(([, init]) => (init as RequestInit | undefined)?.method === "POST");
    expect(JSON.parse((post?.[1] as RequestInit).body as string)).toEqual({ name: "bi-export", scope, ...ALL_DATABASES });
  });

  test("every stored scope has its own badge", async () => {
    const all = [
      { ...CLIENTS[0], id: 11, name: "reader", scope: "read" as const },
      { ...CLIENTS[0], id: 12, name: "writer", scope: "write" as const },
      { ...CLIENTS[0], id: 13, name: "truster", scope: "trusted" as const },
    ];
    fetchMock.mockImplementation(() =>
      Promise.resolve(jsonResponse(200, { items: all, page: 1, pageSize: 20, total: all.length })),
    );
    renderWithProviders(<IntegrationClients />);

    await screen.findByText("writer");
    const table = screen.getByRole("table", { name: "Integration clients" });
    const scopeOf = (name: string) => within(within(table).getByText(name).closest("tr")!).getAllByText(/^(Read|Write, with approval|Write, without approval)$/);
    expect(scopeOf("reader").map((el) => el.textContent)).toEqual(["Read"]);
    expect(scopeOf("writer").map((el) => el.textContent)).toEqual(["Write, with approval"]);
    expect(scopeOf("truster").map((el) => el.textContent)).toEqual(["Write, without approval"]);
  });

  test("the create form offers Read, Write with approval and Write without it, and the hint says what the chosen one may do", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    expect(screen.getByText(/Read: the agent can look everything up and change nothing/)).toBeInTheDocument();
    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    expect((await screen.findAllByRole("option")).map((option) => option.textContent)).toEqual([
      "Read",
      "Write, with approval",
      "Write, without approval",
    ]);

    await user.click(screen.getByRole("option", { name: "Write, with approval" }));
    expect(screen.getByText(/waits until a person approves it/)).toBeInTheDocument();
    expect(screen.queryByText(/Read: the agent can look everything up/)).not.toBeInTheDocument();

    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Write, without approval" }));
    expect(screen.getByText(/everything the agent enters applies at once/)).toBeInTheDocument();
  });

  test("a scope this build does not know shows its raw text in a neutral badge instead of crashing the page", async () => {
    fetchMock.mockImplementation(() =>
      Promise.resolve(
        jsonResponse(200, { items: [{ ...CLIENTS[0], id: 21, name: "from-the-future", scope: "future" }], page: 1, pageSize: 20, total: 1 }),
      ),
    );
    renderWithProviders(<IntegrationClients />);

    const row = (await screen.findByText("from-the-future")).closest("tr")!;
    expect(within(row).getByText("future")).toBeInTheDocument();
  });

  test("a second create remounts the API-key panel masked", async () => {
    let createCount = 0;
    const second = {
      client: { ...CREATED.client, id: 4, name: "dashboard" },
      apiKey: "hypatia_int_secondsecondsecondsecondsecondsecond987654",
    };
    fetchMock.mockImplementation((_url: string, init?: RequestInit) => {
      if ((init?.method ?? "GET") === "POST") {
        createCount += 1;
        return Promise.resolve(jsonResponse(201, createCount === 1 ? CREATED : second));
      }
      return Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }));
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    await user.click(await screen.findByRole("button", { name: "Show password" }));
    expect(screen.getByText(CREATED.apiKey)).toBeInTheDocument();

    await user.type(screen.getByLabelText("Client name"), "dashboard");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    await screen.findByText("API key for “dashboard” — shown only once");
    expect(screen.queryByText(second.apiKey)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Show password" })).toHaveAttribute("aria-pressed", "false");
  });

  test.each([
    { replacement: "another admin account", userId: 2 },
    { replacement: "a fresh login for the same admin", userId: 1 },
  ])("clears a revealed key when $replacement replaces the current login", async ({ userId }) => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    await user.click(await screen.findByRole("button", { name: "Show password" }));
    expect(screen.getByText(CREATED.apiKey)).toBeInTheDocument();

    replaceSession("admin-b", userId);
    await waitFor(() => expect(screen.queryByText(CREATED.apiKey)).not.toBeInTheDocument());
    expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument();
    expect(screen.getByLabelText("Client name")).toHaveValue("");
  });

  test("ignores a create response that completes after the session boundary", async () => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    const create = deferred<Response>();
    let listRequests = 0;
    fetchMock.mockImplementation((_url: string, init?: RequestInit) => {
      if ((init?.method ?? "GET") === "POST") return create.promise;
      listRequests += 1;
      return Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }));
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    replaceSession("admin-b", 1);
    expect(screen.getByLabelText("Client name")).toHaveValue("");

    await act(async () => { create.resolve(jsonResponse(201, CREATED)); });
    await waitFor(() => expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument());
    expect(screen.queryByText(CREATED.apiKey)).not.toBeInTheDocument();
    expect(listRequests).toBe(1);
  });

  test("ignores a create failure that completes after the session boundary", async () => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    const create = deferred<Response>();
    fetchMock.mockImplementation((_url: string, init?: RequestInit) =>
      (init?.method ?? "GET") === "POST"
        ? create.promise
        : Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 })),
    );
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "admin-a-client");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    replaceSession("admin-b", 1);
    await user.type(screen.getByLabelText("Client name"), "admin-b-client");

    await act(async () => { create.reject(new Error("admin A network failure")); });
    await waitFor(() => expect(screen.getByLabelText("Client name")).toHaveValue("admin-b-client"));
    expect(screen.queryByText(/Client creation failed/)).not.toBeInTheDocument();
    expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument();
  });

  test.each(["success", "failure"] as const)(
    "ignores stale revoke %s after replacement session opens its own modal",
    async (outcome) => {
      localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
      localStorage.setItem(USER_ID_KEY, "1");
      const revoke = deferred<Response>();
      let listRequests = 0;
      fetchMock.mockImplementation((url: string, init?: RequestInit) => {
        if ((init?.method ?? "GET") === "POST" && url.endsWith("/revoke")) return revoke.promise;
        listRequests += 1;
        return Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }));
      });
      const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await screen.findByText("warehouse-sync");

      await user.click(screen.getByRole("button", { name: "Revoke API key for warehouse-sync" }));
      let dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
      await user.click(within(dialog).getByRole("button", { name: "Revoke" }));

      replaceSession("admin-b", 2);
      await user.type(screen.getByLabelText("Client name"), "admin-b-client");
      await user.click(screen.getByRole("button", { name: "Revoke API key for warehouse-sync" }));
      dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });

      await act(async () => {
        if (outcome === "success") revoke.resolve(new Response(null, { status: 204 }));
        else revoke.reject(new Error("admin A network failure"));
      });

      await waitFor(() => expect(screen.getByLabelText("Client name")).toHaveValue("admin-b-client"));
      expect(screen.getByRole("dialog", { name: "Revoke this API key?" })).toBeInTheDocument();
      expect(within(dialog).queryByText(/API key revocation failed/)).not.toBeInTheDocument();
      expect(toast).not.toHaveBeenCalled();
      expect(listRequests).toBe(1);
      toast.mockRestore();
    },
  );

  test("reveals the one-time key without waiting for the list refetch", async () => {
    const refresh = deferred<Response>();
    let listRequests = 0;
    fetchMock.mockImplementation((_url: string, init?: RequestInit) => {
      if ((init?.method ?? "GET") === "POST") return Promise.resolve(jsonResponse(201, CREATED));
      listRequests += 1;
      return listRequests === 1
        ? Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }))
        : refresh.promise;
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));

    expect(await screen.findByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add client" })).not.toHaveAttribute("data-loading");
    expect(screen.getByLabelText("Client name")).toHaveValue("");
    expect(listRequests).toBe(2);
    await act(async () => { refresh.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 })); });
  });

  test("confirms a revoke, POSTs it, and shows success", async () => {
    serve();
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.click(screen.getByRole("button", { name: "Revoke API key for warehouse-sync" }));
    const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));

    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/integration-clients/1/revoke",
      expect.objectContaining({ method: "POST" }),
    ));
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "API key revoked", color: "teal" }));
    toast.mockRestore();
  });

  test("maps create and revoke failures inline", async () => {
    serve({ createStatus: 400, revokeStatus: 409 });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bad");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    expect(await screen.findByText(/non-empty, single-line client name/)).toBeInTheDocument();

    await user.type(screen.getByLabelText("Client name"), "-edited");
    expect(screen.queryByText(/non-empty, single-line client name/)).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Revoke API key for warehouse-sync" }));
    const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    expect(await within(dialog).findByText("This API key has already been revoked.")).toBeInTheDocument();
  });

  describe("a revoke the server refuses", () => {
    const WARE = CLIENTS[0];
    /** The list as the server has it: `clients` is changed by a test to what the server knows after the failed revoke. */
    function serveRevoke(revokeStatus: number, after: () => unknown[]) {
      let listCalls = 0;
      let clients: unknown[] = [WARE, { ...CREATED.client, lastUsedAt: null }];
      fetchMock.mockImplementation((url: string, init?: RequestInit) => {
        const method = init?.method ?? "GET";
        if (method === "POST" && url.endsWith("/revoke")) {
          clients = after();
          return Promise.resolve(jsonResponse(revokeStatus, { title: "No", status: revokeStatus }));
        }
        if (method === "POST") return Promise.resolve(jsonResponse(201, CREATED));
        listCalls += 1;
        return Promise.resolve(jsonResponse(200, { items: clients, page: 1, pageSize: 20, total: clients.length }));
      });
      return { listCalls: () => listCalls };
    }

    async function showKeyOfBiExport(user: ReturnType<typeof userEvent.setup>) {
      await screen.findByText("warehouse-sync");
      await user.type(screen.getByLabelText("Client name"), "bi-export");
      await user.click(screen.getByRole("button", { name: "Add client" }));
      await screen.findByText("API key for “bi-export” — shown only once");
      await screen.findByRole("button", { name: "Revoke API key for bi-export" });
    }

    test.each([
      { status: 409, text: "This API key has already been revoked.", row: "revoked" },
      { status: 404, text: "This integration client no longer exists.", row: "gone" },
    ])("$status: the list is read again, the key of that client is dead and goes, the dialog and its message stay", async ({ status, text, row }) => {
      const server = serveRevoke(status, () => (row === "gone" ? [WARE] : [WARE, { ...CREATED.client, lastUsedAt: null, revoked: true }]));
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await showKeyOfBiExport(user);
      const listed = server.listCalls();

      await user.click(screen.getByRole("button", { name: "Revoke API key for bi-export" }));
      const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
      await user.click(within(dialog).getByRole("button", { name: "Revoke" }));

      expect(await within(dialog).findByText(text)).toBeInTheDocument();
      expect(within(dialog).getByText(/The API key for “bi-export” will stop working/)).toBeInTheDocument();
      await waitFor(() => expect(server.listCalls()).toBe(listed + 1));
      expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument();
      await waitFor(() =>
        row === "gone"
          ? expect(screen.queryByRole("button", { name: "Revoke API key for bi-export" })).not.toBeInTheDocument()
          : expect(within(screen.getByRole("table")).getByText("Revoked")).toBeInTheDocument(),
      );
      expect(within(screen.getByRole("table")).queryByRole("button", { name: "Revoke API key for bi-export" })).not.toBeInTheDocument();
    });

    test("409 on another client leaves the key panel of the one just created alone", async () => {
      serveRevoke(409, () => [{ ...WARE, revoked: true }, { ...CREATED.client, lastUsedAt: null }]);
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await showKeyOfBiExport(user);

      await user.click(screen.getByRole("button", { name: "Revoke API key for warehouse-sync" }));
      const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
      await user.click(within(dialog).getByRole("button", { name: "Revoke" }));

      await within(dialog).findByText("This API key has already been revoked.");
      expect(screen.getByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
    });

    test("another failure (500) changes nothing: the key stays, the list is not read again, and a retry works", async () => {
      let attempts = 0;
      let listCalls = 0;
      fetchMock.mockImplementation((url: string, init?: RequestInit) => {
        const method = init?.method ?? "GET";
        if (method === "POST" && url.endsWith("/revoke")) {
          attempts += 1;
          return Promise.resolve(attempts === 1 ? jsonResponse(500, { title: "Boom", status: 500 }) : new Response(null, { status: 204 }));
        }
        if (method === "POST") return Promise.resolve(jsonResponse(201, CREATED));
        listCalls += 1;
        return Promise.resolve(jsonResponse(200, { items: [WARE, { ...CREATED.client, lastUsedAt: null }], page: 1, pageSize: 20, total: 2 }));
      });
      const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await showKeyOfBiExport(user);
      const listed = listCalls;

      await user.click(screen.getByRole("button", { name: "Revoke API key for bi-export" }));
      const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
      await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
      expect(await within(dialog).findByText("API key revocation failed (500)")).toBeInTheDocument();
      expect(listCalls).toBe(listed);
      expect(screen.getByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
      expect(toast).not.toHaveBeenCalled();

      await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
      await waitFor(() => expect(screen.queryByRole("dialog", { name: "Revoke this API key?" })).not.toBeInTheDocument());
      expect(attempts).toBe(2);
      expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "API key revoked" }));
      expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument();
      toast.mockRestore();
    });
  });
});
