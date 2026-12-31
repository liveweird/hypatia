import { notifications } from "@mantine/notifications";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import i18n from "../i18n";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { switches } from "../test/switchFixtures";
import AgentAccessCard from "./AgentAccessCard";
import TelemetryCard from "./TelemetryCard";

beforeEach(() => {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  vi.spyOn(notifications, "show").mockImplementation(() => "id");
});

afterEach(async () => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

const toasts = () => vi.mocked(notifications.show).mock.calls.map(([toast]) => toast.message);

/** A key as the list gives it, as far as the count reads it. */
const key = (id: number, revoked = false, scope = "write") => ({ id, revoked, scope });

interface Server {
  agents?: boolean;
  telemetry?: boolean;
  /** What a `PUT` is answered with; 204 changes the state. */
  save?: () => Response | Promise<Response>;
  /** The keys, every page of them. */
  keys?: () => Response | Promise<Response>;
}

/** The switches as a server holds them: a `PUT` that succeeds changes what the next read says. */
function serve({ agents = true, telemetry = true, save, keys }: Server = {}) {
  const held = { AGENT_ACCESS: agents, TELEMETRY: telemetry };
  const change = (name: keyof typeof held) => async (_url: string, init?: RequestInit) => {
    const answer = save ? await save() : new Response(null, { status: 204 });
    if (answer.ok) held[name] = (JSON.parse(init?.body as string) as { enabled: boolean }).enabled;
    return answer;
  };
  const routes: MockRoute[] = [
    { match: "/api/v1/switches", respond: () => jsonResponse(200, switches(held)) },
    { method: "PUT", match: "/api/v1/switches/AGENT_ACCESS", respond: change("AGENT_ACCESS") },
    { method: "PUT", match: "/api/v1/switches/TELEMETRY", respond: change("TELEMETRY") },
    {
      match: "/api/v1/integration-clients",
      respond: keys ?? (() => jsonResponse(200, { items: [key(1), key(2), key(3, true)], page: 1, pageSize: 100, total: 3 })),
    },
  ];
  const fetchMock = mockFetch(routes);
  vi.stubGlobal("fetch", fetchMock);
  const requests = (method: string, path: string) =>
    fetchMock.mock.calls.filter(([url, init]) => (init?.method ?? "GET") === method && url.split("?")[0] === path);
  return { fetchMock, held, requests };
}

/** Requests that wait for [gate] before they are sent on. */
const heldBehind =
  (gate: Promise<void>, send: typeof fetch): typeof fetch =>
  async (...request) => {
    await gate;
    return send(...request);
  };

const agentSwitch = () => screen.findByRole("switch", { name: "Allow agent access" });
const telemetrySwitch = () => screen.findByRole("switch", { name: "Collect telemetry" });

describe("The switch cards", () => {
  test("are for an administrator only, who alone asks", () => {
    localStorage.clear();
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(
      <>
        <AgentAccessCard />
        <TelemetryCard />
      </>,
    );
    expect(screen.queryByRole("heading")).not.toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("say what each switch does and that it is on, and nothing about a change that never happened", async () => {
    serve();
    renderWithProviders(
      <>
        <AgentAccessCard />
        <TelemetryCard />
      </>,
    );
    expect(await agentSwitch()).toBeChecked();
    expect(await telemetrySwitch()).toBeChecked();
    expect(screen.getByRole("heading", { level: 3, name: "Agent access (MCP)" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 3, name: "Telemetry" })).toBeInTheDocument();
    expect(screen.getAllByText("On")).toHaveLength(2);
    expect(screen.getByText(/nothing is collected, and the figures collected so far stay/)).toBeInTheDocument();
    expect(screen.queryByText(/Last changed/)).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("say who changed a switch last and when", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/switches",
          respond: () => jsonResponse(200, switches({}, { updatedAt: Date.UTC(2026, 11, 30), updatedByName: "Anna Admin" })),
        },
      ]),
    );
    renderWithProviders(<TelemetryCard />);
    const line = await screen.findByText(/Last changed by Anna Admin,/);
    expect(line.querySelector("time")).toHaveAttribute("dateTime", "2026-12-30T00:00:00.000Z");
  });

  test("say only when, where nobody is named", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([{ match: "/api/v1/switches", respond: () => jsonResponse(200, switches({}, { updatedAt: 0, updatedByName: null })) }]),
    );
    renderWithProviders(<TelemetryCard />);
    expect(await screen.findByText("Last changed", { exact: false })).not.toHaveTextContent("by");
  });

  test("give the address that agents use, on this origin, to copy, and the way to their keys", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    const address = `${window.location.origin}/integration/mcp`;
    expect(screen.getByText(address)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Copy address" }));
    expect(await screen.findByRole("button", { name: "Address copied" })).toBeInTheDocument();
    expect(await navigator.clipboard.readText()).toBe(address);
    expect(screen.getByRole("link", { name: "Manage API keys in Integration clients" })).toHaveAttribute("href", "/integration-clients");
  });

  test("ask before agent access is turned on, saying how many active keys work at once; a cancel changes nothing", async () => {
    const server = serve({ agents: false });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog", { name: "Turn on agent access?" });
    expect(await within(dialog).findByText(/^2 active API keys work at once\. If a key should no longer work, revoke it/)).toBeInTheDocument();
    expect(within(dialog).queryByText(/without approval/)).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(await agentSwitch()).not.toBeChecked();
    expect(server.requests("PUT", "/api/v1/switches/AGENT_ACCESS")).toHaveLength(0);
  });

  test("say how many of the keys that will work write without approval, a revoked one left out", async () => {
    const items = [key(1, false, "trusted"), key(2), key(3, true, "trusted"), key(4, false, "read")];
    serve({ agents: false, keys: () => jsonResponse(200, { items, page: 1, pageSize: 100, total: 4 }) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const words = await screen.findByText(/^3 active API keys work at once\./);
    expect(words).toHaveTextContent("Keys that write without approval: 1. What their agents enter applies at once.");
  });

  test("say that no agent can connect yet where no key is active", async () => {
    serve({ agents: false, keys: () => jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 0 }) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    expect(await screen.findByText("No API key is active, so no agent can connect yet.")).toBeInTheDocument();
  });

  test("warn of every key where they cannot be counted, and still let agent access be turned on", async () => {
    serve({ agents: false, keys: () => jsonResponse(500, {}) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/^Every active API key works at once, also a key that writes without approval\./)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Turn on" }));
    await waitFor(async () => expect(await agentSwitch()).toBeChecked());
  });

  test("keep the question open with the reason when turning on fails", async () => {
    serve({ agents: false, save: () => jsonResponse(500, {}) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Turn on" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Agent access was not turned on");
    expect(screen.getAllByRole("alert", { hidden: true })).toHaveLength(1);
    expect(toasts()).toEqual([]);
  });

  test("turn agent access on once confirmed, and read the state again", async () => {
    const server = serve({ agents: false });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    expect(await agentSwitch()).not.toBeChecked();
    expect(screen.getByText("Off")).toBeInTheDocument();
    await user.click(await agentSwitch());
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Turn on" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(await agentSwitch()).toBeChecked();
    expect(server.requests("PUT", "/api/v1/switches/AGENT_ACCESS")[0][1]?.body).toBe('{"enabled":true}');
    expect(server.requests("GET", "/api/v1/switches")).toHaveLength(2);
    expect(toasts()).toEqual(["Agent access turned on"]);
  });

  test("ask before agent access is turned off, saying how many active keys stop working; a cancel changes nothing", async () => {
    const server = serve();
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog", { name: "Turn off agent access?" });
    expect(await within(dialog).findByText(/^2 active API keys stop working\. Keys are kept/)).toBeInTheDocument();
    expect(await agentSwitch()).toBeChecked();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(await agentSwitch()).toBeChecked();
    expect(server.requests("PUT", "/api/v1/switches/AGENT_ACCESS")).toHaveLength(0);
  });

  test("turn agent access off once confirmed, and close the question", async () => {
    const server = serve();
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog", { name: "Turn off agent access?" });
    await user.click(within(dialog).getByRole("button", { name: "Turn off" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(await agentSwitch()).not.toBeChecked();
    expect(server.requests("PUT", "/api/v1/switches/AGENT_ACCESS")[0][1]?.body).toBe('{"enabled":false}');
    expect(toasts()).toEqual(["Agent access turned off"]);
  });

  test("count the active keys of every page", async () => {
    let page = 0;
    const server = serve({
      keys: () => {
        page += 1;
        const items = page === 1 ? Array.from({ length: 100 }, (_, i) => key(i + 1, i % 2 === 0)) : [key(101)];
        return jsonResponse(200, { items, page, pageSize: 100, total: 101 });
      },
    });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    expect(await screen.findByText(/^51 active API keys stop working\./)).toBeInTheDocument();
    expect(server.requests("GET", "/api/v1/integration-clients").map(([url]) => url)).toEqual([
      "/api/v1/integration-clients?page=1&pageSize=100",
      "/api/v1/integration-clients?page=2&pageSize=100",
    ]);
  });

  test("say that nothing stops working where no key is active", async () => {
    serve({ keys: () => jsonResponse(200, { items: [key(1, true)], page: 1, pageSize: 100, total: 1 }) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    expect(await screen.findByText(/^No API key is active, so nothing stops working\./)).toBeInTheDocument();
  });

  test("give no number where the keys cannot be counted, and still let agent access be turned off", async () => {
    serve({ keys: () => jsonResponse(500, {}) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/^Every active API key stops working\./)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Turn off" }));
    await waitFor(async () => expect(await agentSwitch()).not.toBeChecked());
  });

  test("keep the question open with the reason when turning off fails, and forget it once cancelled", async () => {
    serve({ save: () => jsonResponse(500, {}) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Turn off" }));
    const alert = await within(dialog).findByRole("alert");
    expect(alert).toHaveTextContent("Agent access was not turned off");
    expect(alert).toHaveTextContent("500");
    expect(screen.getAllByRole("alert", { hidden: true })).toHaveLength(1);
    expect(await screen.findByRole("switch", { name: "Allow agent access", hidden: true })).toBeChecked();
    expect(toasts()).toEqual([]);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(await agentSwitch()).toBeChecked();
  });

  test("say that it worked once the new state was read, not before", async () => {
    const server = serve({ agents: false });
    const readsWhenSaid: number[] = [];
    vi.mocked(notifications.show).mockImplementation(() => {
      readsWhenSaid.push(server.requests("GET", "/api/v1/switches").length);
      return "id";
    });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    await user.click(await screen.findByRole("button", { name: "Turn on" }));
    await waitFor(() => expect(readsWhenSaid).toEqual([2]));
  });

  test("count the keys anew each time the question is asked", async () => {
    let active = 1;
    serve({ keys: () => jsonResponse(200, { items: Array.from({ length: active }, (_, i) => key(i + 1)), page: 1, pageSize: 100, total: active }) });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await agentSwitch());
    expect(await screen.findByText(/^1 active API key stops working\./)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    active = 3;
    let answer: () => void = () => {};
    const held = new Promise<void>((resolve) => (answer = resolve));
    vi.stubGlobal("fetch", heldBehind(held, globalThis.fetch));
    await user.click(await agentSwitch());
    expect(await screen.findByText(/^Every active API key stops working\./)).toBeInTheDocument();
    answer();
    expect(await screen.findByText(/^3 active API keys stop working\./)).toBeInTheDocument();
  });

  test("turn telemetry off without asking", async () => {
    const server = serve();
    const user = userEvent.setup();
    renderWithProviders(<TelemetryCard />);
    await user.click(await telemetrySwitch());
    await waitFor(async () => expect(await telemetrySwitch()).not.toBeChecked());
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(server.requests("PUT", "/api/v1/switches/TELEMETRY")[0][1]?.body).toBe('{"enabled":false}');
    expect(toasts()).toEqual(["Telemetry turned off"]);
  });

  test("show the state that was read while a change is on its way, and send no second one", async () => {
    let answer: (response: Response) => void = () => {};
    const server = serve({ save: () => new Promise<Response>((resolve) => (answer = resolve)) });
    const user = userEvent.setup();
    renderWithProviders(<TelemetryCard />);
    await user.click(await telemetrySwitch());
    expect(await telemetrySwitch()).toBeChecked();
    expect(await telemetrySwitch()).toHaveAttribute("aria-busy", "true");
    await user.click(await telemetrySwitch());
    expect(server.requests("PUT", "/api/v1/switches/TELEMETRY")).toHaveLength(1);
    answer(new Response(null, { status: 204 }));
    await waitFor(async () => expect(await telemetrySwitch()).not.toBeChecked());
    expect(await telemetrySwitch()).toHaveAttribute("aria-busy", "false");
  });

  test("leave the old state after a failed save, with the reason", async () => {
    serve({ save: () => jsonResponse(500, {}) });
    const user = userEvent.setup();
    renderWithProviders(<TelemetryCard />);
    await user.click(await telemetrySwitch());
    expect(await screen.findByRole("alert")).toHaveTextContent("500");
    expect(await telemetrySwitch()).toBeChecked();
    expect(toasts()).toEqual([]);
  });

  test("say that somebody else is changing the switch, not that a database is busy", async () => {
    serve({ save: () => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: [] }) });
    const user = userEvent.setup();
    renderWithProviders(<TelemetryCard />);
    await user.click(await telemetrySwitch());
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Somebody else is changing this switch, so nothing changed. Try again shortly.",
    );
    expect(await telemetrySwitch()).toBeChecked();
  });

  test("show no state that cannot be read", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/switches", respond: () => jsonResponse(500, {}) }]));
    renderWithProviders(<TelemetryCard />);
    expect(await screen.findByRole("alert")).toHaveTextContent("This setting could not be loaded");
    expect(screen.queryByRole("switch")).not.toBeInTheDocument();
    expect(screen.queryByText("On")).not.toBeInTheDocument();
    expect(screen.queryByText("Off")).not.toBeInTheDocument();
  });

  test("show no old state when the read after a save fails", async () => {
    let reads = 0;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/switches", respond: () => (reads++ === 0 ? jsonResponse(200, switches()) : jsonResponse(500, {})) },
        { method: "PUT", match: "/api/v1/switches/TELEMETRY", respond: () => new Response(null, { status: 204 }) },
      ]),
    );
    const user = userEvent.setup();
    renderWithProviders(<TelemetryCard />);
    await user.click(await telemetrySwitch());
    expect(await screen.findByRole("alert")).toHaveTextContent("This setting could not be loaded");
    expect(screen.queryByRole("switch")).not.toBeInTheDocument();
  });

  test("speak Polish, with the form of the number", async () => {
    await i18n.changeLanguage("pl");
    serve();
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await screen.findByRole("switch", { name: "Zezwalaj na dostęp agentów" }));
    const dialog = await screen.findByRole("dialog", { name: "Wyłączyć dostęp agentów?" });
    expect(await within(dialog).findByText(/^2 aktywne klucze API przestaną działać\./)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Wyłącz" })).toBeInTheDocument();
  });

  test("ask in Polish before turning on, with the form of the number", async () => {
    await i18n.changeLanguage("pl");
    serve({ agents: false });
    const user = userEvent.setup();
    renderWithProviders(<AgentAccessCard />);
    await user.click(await screen.findByRole("switch", { name: "Zezwalaj na dostęp agentów" }));
    const dialog = await screen.findByRole("dialog", { name: "Włączyć dostęp agentów?" });
    expect(await within(dialog).findByText(/^2 aktywne klucze API zaczną od razu działać\./)).toBeInTheDocument();
  });
});
