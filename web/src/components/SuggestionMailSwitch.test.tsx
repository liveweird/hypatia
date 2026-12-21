import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { renderWithProviders, screen, waitFor } from "../test/render";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import i18n from "../i18n";
import SuggestionMailSwitch from "./SuggestionMailSwitch";

const ME = {
  id: 7,
  name: "Alice",
  email: "alice@hypatia.local",
  roles: [],
  disabledFeatures: [],
  language: "en",
  sso: false,
  hasPassword: true,
  suggestionMail: false,
};

/** The server: what it holds for the person, and what a save answers. */
function server(options: { mailEnabled?: boolean; mail?: boolean; save?: () => Response } = {}) {
  const state = { mail: options.mail ?? false };
  const routes: MockRoute[] = [
    { match: "/api/v1/users/7", respond: () => jsonResponse(200, { ...ME, suggestionMail: state.mail }) },
    { match: "/api/v1/login/options", respond: { status: 200, body: { sso: null, mailEnabled: options.mailEnabled ?? true } } },
    {
      method: "PUT",
      match: "/api/v1/users/7/suggestion-mail",
      respond: (_url, init) => {
        const answer = options.save?.() ?? new Response(null, { status: 204 });
        if (answer.status === 204) state.mail = (JSON.parse(String(init?.body)) as { enabled: boolean }).enabled;
        return answer;
      },
    },
  ];
  const fetchMock = mockFetch(routes);
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, state };
}

const puts = (fetchMock: ReturnType<typeof server>["fetchMock"]) =>
  fetchMock.mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === "PUT");

describe("SuggestionMailSwitch", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "7");
  });
  afterEach(async () => {
    vi.unstubAllGlobals();
    localStorage.clear();
    await i18n.changeLanguage("en");
  });

  test("is a labelled switch with its one line, off until the person turns it on, and saves at once", async () => {
    const { fetchMock, state } = server();
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch", { name: "Email me when suggestions are waiting" });
    await waitFor(() => expect(toggle).toBeEnabled());
    expect(toggle).not.toBeChecked();
    expect(toggle).toHaveAccessibleDescription("At most once a day, and only when something new waits.");

    await userEvent.click(toggle);
    await waitFor(() => expect(toggle).toBeChecked());
    expect(JSON.parse(String(puts(fetchMock)[0][1]?.body))).toEqual({ enabled: true });
    expect(state.mail).toBe(true);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    await userEvent.click(toggle);
    await waitFor(() => expect(toggle).not.toBeChecked());
    expect(JSON.parse(String(puts(fetchMock)[1][1]?.body))).toEqual({ enabled: false });
  });

  test("shows what the server holds", async () => {
    server({ mail: true });
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch", { name: "Email me when suggestions are waiting" });
    await waitFor(() => expect(toggle).toBeChecked());
  });

  test("a failed save says so and the switch shows what the server holds", async () => {
    const { state } = server({ save: () => jsonResponse(500, { title: "Internal Server Error", status: 500 }) });
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch");
    await waitFor(() => expect(toggle).toBeEnabled());
    await userEvent.click(toggle);
    expect(await screen.findByRole("alert")).toHaveTextContent("Save failed (500)");
    await waitFor(() => expect(toggle).not.toBeChecked());
    expect(state.mail).toBe(false);
    expect(toggle).toBeEnabled();
  });

  test("a deployment that cannot send mail says so and does not offer the switch", async () => {
    const { fetchMock } = server({ mailEnabled: false });
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch", { name: "Email me when suggestions are waiting" });
    await waitFor(() => expect(toggle).toBeDisabled());
    expect(toggle).toHaveAccessibleDescription("This deployment cannot send email, so this is not available.");
    expect(puts(fetchMock)).toHaveLength(0);
  });

  test("a choice that was made before mail was switched off can still be taken back", async () => {
    server({ mailEnabled: false, mail: true });
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch");
    await waitFor(() => expect(toggle).toBeChecked());
    expect(toggle).toBeEnabled();
    await userEvent.click(toggle);
    await waitFor(() => expect(toggle).not.toBeChecked());
  });

  test("a server that cannot send mail answers 503 and the reason is said in our words", async () => {
    server({ save: () => jsonResponse(503, { title: "Service Unavailable", status: 503, detail: "This deployment cannot send email" }) });
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch");
    await waitFor(() => expect(toggle).toBeEnabled());
    await userEvent.click(toggle);
    expect(await screen.findByRole("alert")).toHaveTextContent("This deployment cannot send email, so this is not available.");
    expect(toggle).not.toBeChecked();
  });

  test("is in Polish when the interface is", async () => {
    server();
    await i18n.changeLanguage("pl");
    renderWithProviders(<SuggestionMailSwitch />);
    const toggle = await screen.findByRole("switch", { name: "Powiadamiaj mnie e-mailem o oczekujących propozycjach" });
    expect(toggle).toHaveAccessibleDescription("Najwyżej raz na dobę i tylko wtedy, gdy czeka coś nowego.");
  });

  test("is not there when nobody is signed in", () => {
    localStorage.removeItem("hypatia.auth.userId");
    server();
    renderWithProviders(<SuggestionMailSwitch />);
    expect(screen.queryByRole("switch")).not.toBeInTheDocument();
  });

  test("tells when the choice cannot be read", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/users/7", respond: { status: 500, body: { status: 500 } } },
        { match: "/api/v1/login/options", respond: { status: 200, body: { sso: null, mailEnabled: true } } },
      ]),
    );
    renderWithProviders(<SuggestionMailSwitch />);
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(screen.getByRole("switch")).toBeDisabled();
  });
});
