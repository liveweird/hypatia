import userEvent from "@testing-library/user-event";
import { Route, Routes } from "react-router-dom";
import { afterEach, describe, expect, test, vi } from "vitest";
import { jsonResponse, mockFetch } from "../test/http";
import { NEVER_SET_UP, mailSettings } from "../test/mailFixtures";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { ssoSettings } from "../test/ssoFixtures";
import { switches } from "../test/switchFixtures";
import Settings from "./Settings";

afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

function renderPage() {
  return renderWithProviders(
    <Routes>
      <Route path="/" element={<p>Home page</p>} />
      <Route path="/settings" element={<Settings />} />
    </Routes>,
    { route: "/settings" },
  );
}

describe("Settings page", () => {
  test("shows an administrator the cards of outgoing mail and single sign-on, and the two switches", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/mail/settings", respond: () => jsonResponse(200, mailSettings()) },
        { match: "/api/v1/sso/settings", respond: () => jsonResponse(200, ssoSettings()) },
        { match: "/api/v1/switches", respond: () => jsonResponse(200, switches({ AGENT_ACCESS: false })) },
      ]),
    );
    renderPage();
    expect(screen.getByRole("heading", { level: 2, name: "Settings" })).toBeInTheDocument();
    expect(await screen.findByRole("button", { name: "Edit mail settings" })).toBeInTheDocument();
    expect(await screen.findByRole("switch", { name: "Offer single sign-on" })).toBeChecked();
    expect(await screen.findByRole("switch", { name: "Allow agent access" })).not.toBeChecked();
    expect(screen.getByRole("switch", { name: "Collect telemetry" })).toBeChecked();
    expect(screen.getAllByRole("heading", { level: 3 }).map((heading) => heading.textContent)).toEqual([
      "Outgoing mail",
      "Single sign-on",
      "Agent access (MCP)",
      "Telemetry",
    ]);
  });

  test("a new public address reaches single sign-on, whose way to the mail settings is the card above", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    let publicUrl: string | null = null;
    const address = () => (publicUrl === null ? null : `${publicUrl}/api/v1/login/sso/callback`);
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/mail/settings", respond: () => jsonResponse(200, mailSettings({ ...NEVER_SET_UP, publicUrl })) },
        {
          method: "PUT",
          match: "/api/v1/mail/settings",
          respond: () => {
            publicUrl = "https://hypatia.example.test";
            return jsonResponse(200, mailSettings({ ...NEVER_SET_UP, publicUrl, revision: 1 }));
          },
        },
        {
          match: "/api/v1/sso/settings",
          respond: () => jsonResponse(200, ssoSettings({ redirectUri: address(), postLogoutRedirectUri: address() })),
        },
        { match: "/api/v1/switches", respond: () => jsonResponse(200, switches()) },
        { match: "/api/v1/login/options", respond: () => jsonResponse(200, { sso: null }) },
      ]),
    );
    renderPage();
    const user = userEvent.setup();
    const setUpMail = await screen.findByRole("button", { name: "Set up mail" });
    await user.click(await screen.findByRole("button", { name: "Go to the mail settings" }));
    expect(setUpMail).toHaveFocus();

    await user.keyboard("{Enter}");
    const dialog = within(await screen.findByRole("dialog", { name: "Mail settings" }));
    await user.type(dialog.getByRole("textbox", { name: "Public address" }), "https://hypatia.example.test");
    await user.click(dialog.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.queryByRole("alert", { name: "No public address" })).not.toBeInTheDocument());
  });

  test("sends everybody else to the overview, and asks for nothing", () => {
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderPage();
    expect(screen.getByText("Home page")).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
