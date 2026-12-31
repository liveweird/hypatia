import { Route, Routes } from "react-router-dom";
import { afterEach, describe, expect, test, vi } from "vitest";
import { jsonResponse, mockFetch } from "../test/http";
import { mailSettings } from "../test/mailFixtures";
import { renderWithProviders, screen } from "../test/render";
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
  test("shows an administrator the card of outgoing mail and the two switches", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/mail/settings", respond: () => jsonResponse(200, mailSettings()) },
        { match: "/api/v1/switches", respond: () => jsonResponse(200, switches({ AGENT_ACCESS: false })) },
      ]),
    );
    renderPage();
    expect(screen.getByRole("heading", { level: 2, name: "Settings" })).toBeInTheDocument();
    expect(await screen.findByRole("button", { name: "Edit mail settings" })).toBeInTheDocument();
    expect(await screen.findByRole("switch", { name: "Allow agent access" })).not.toBeChecked();
    expect(screen.getByRole("switch", { name: "Collect telemetry" })).toBeChecked();
    expect(screen.getAllByRole("heading", { level: 3 }).map((heading) => heading.textContent)).toEqual([
      "Outgoing mail",
      "Agent access (MCP)",
      "Telemetry",
    ]);
  });

  test("sends everybody else to the overview, and asks for nothing", () => {
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderPage();
    expect(screen.getByText("Home page")).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
