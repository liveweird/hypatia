import { QueryClient } from "@tanstack/react-query";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { SWITCHES_KEY } from "../api/switches";
import i18n from "../i18n";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders, screen, waitFor } from "../test/render";
import { switches } from "../test/switchFixtures";
import AgentAccessNotice from "./AgentAccessNotice";

beforeEach(() => {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
});

afterEach(async () => {
  vi.unstubAllGlobals();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

function setup(respond: () => Response | Promise<Response>) {
  const fetchMock = mockFetch([{ match: "/api/v1/switches", respond }]);
  vi.stubGlobal("fetch", fetchMock);
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return { fetchMock, queryClient, ...renderWithProviders(<AgentAccessNotice />, { queryClient }) };
}

describe("The notice that agent access is off", () => {
  test("says that keys can be prepared but do not work yet, and leads to Settings", async () => {
    setup(() => jsonResponse(200, switches({ AGENT_ACCESS: false })));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Agent access is offYou can prepare keys here, but they do not work until agent access is turned on.",
    );
    expect(screen.getByRole("link", { name: "Turn it on in Settings" })).toHaveAttribute("href", "/settings");
  });

  test("is not there while agent access is on", async () => {
    const { fetchMock } = setup(() => jsonResponse(200, switches({ TELEMETRY: false })));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("is not there while the state is read", () => {
    setup(() => new Promise<Response>(() => {}));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("is not there when the state cannot be read", async () => {
    const { fetchMock } = setup(() => jsonResponse(500, {}));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("goes when a later read fails: what was read before may no longer hold", async () => {
    let reads = 0;
    const { fetchMock, queryClient } = setup(() =>
      reads++ === 0 ? jsonResponse(200, switches({ AGENT_ACCESS: false })) : jsonResponse(500, {}),
    );
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    await queryClient.invalidateQueries({ queryKey: SWITCHES_KEY });
    expect(fetchMock).toHaveBeenCalledTimes(2);
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    setup(() => jsonResponse(200, switches({ AGENT_ACCESS: false })));
    expect(await screen.findByRole("alert")).toHaveTextContent("Dostęp agentów jest wyłączony");
    expect(screen.getByRole("link", { name: "Włącz go w Ustawieniach" })).toBeInTheDocument();
  });
});
