import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { MantineProvider } from "@mantine/core";
import { createMemoryRouter, RouterProvider } from "react-router-dom";
import { render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { appRoutes } from "./App";
import { APP_VERSION } from "./changelog/version";
import { asset, page } from "./test/assetFixtures";
import { classification, overview } from "./test/databaseFixtures";
import { jsonResponse, mockFetch } from "./test/http";
import { switches } from "./test/switchFixtures";
import { currentFixture, historyFixture } from "./test/telemetryFixtures";

// The telemetry panel's lazy chart chunk draws with recharts, which has no layout under happy-dom.
vi.mock("@mantine/charts", () => ({ LineChart: () => <div data-testid="line-chart" /> }));

const TOKEN_KEY = "hypatia.auth.token";

function renderApp(route: string) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <MantineProvider env="test" theme={{ respectReducedMotion: true }}>
      <QueryClientProvider client={queryClient}>
        <RouterProvider router={createMemoryRouter(appRoutes, { initialEntries: [route] })} />
      </QueryClientProvider>
    </MantineProvider>,
  );
}

describe("App shell", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  describe("when authenticated", () => {
    beforeEach(() => {
      localStorage.setItem(TOKEN_KEY, "fake-token");
      // The shell's own requests (the account menu's identity) answer an empty body.
      vi.stubGlobal("fetch", mockFetch([]));
    });

    test("renders the brand and the Overview page at /", async () => {
      renderApp("/");
      expect(await screen.findByRole("heading", { level: 2, name: "Overview" })).toBeInTheDocument();
      expect(screen.getByText("Hypatia")).toBeInTheDocument();
    });

    test("the brand link opens the home page", async () => {
      renderApp("/changelog");
      await screen.findByRole("heading", { level: 2, name: "Changelog" }, { timeout: 5000 });
      expect(screen.getByRole("link", { name: "Hypatia" })).toHaveAttribute("href", "/");
    });

    test("the button of the phone menu has a name and says whether the menu is open", async () => {
      renderApp("/");
      await screen.findByRole("heading", { level: 2, name: "Overview" });
      // Hidden at the width of the test DOM, so it has no computed name there; the browser journey asks for the role and the name.
      const button = document.querySelector(".mantine-Burger-root")!;
      expect(button).toHaveAttribute("aria-label", "Menu");
      expect(button).toHaveAttribute("aria-expanded", "false");
      const navbar = document.querySelector(".mantine-AppShell-navbar")!;
      expect(navbar).toHaveAttribute("data-closed");
      expect(button).toHaveAttribute("aria-controls", navbar.id);
      await userEvent.click(button);
      expect(button).toHaveAttribute("aria-expanded", "true");
      expect(navbar).not.toHaveAttribute("data-closed");
    });

    test("the navbar shows the version stamp", async () => {
      renderApp("/");
      expect(await screen.findByText(new RegExp(`v${APP_VERSION.replace(/\./g, "\\.")}`))).toBeInTheDocument();
    });

    test("a regular session sees no Administration section, and account items live in the header menu", async () => {
      renderApp("/");
      await screen.findByRole("heading", { level: 2, name: "Overview" });
      expect(screen.queryByRole("group", { name: "Administration" })).not.toBeInTheDocument();
      expect(screen.queryByRole("link", { name: "Change password" })).not.toBeInTheDocument();
    });

    test("the menu offers the owners to decide where Toadie is read", async () => {
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/toadie", respond: { status: 200, body: { browserUrl: null, reading: { enabled: true } } } },
          { match: "/api/v1/owner-questions", respond: { status: 200, body: page([]) } },
        ]),
      );
      renderApp("/");
      expect(await screen.findByRole("link", { name: "Owners to decide" })).toHaveAttribute("href", "/owner-questions");
    });

    test("that leaf carries how many wait, and its name says what the number is", async () => {
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/toadie", respond: { status: 200, body: { browserUrl: null, reading: { enabled: true } } } },
          { match: "/api/v1/owner-questions", respond: { status: 200, body: page([], 3) } },
        ]),
      );
      renderApp("/");
      const link = await screen.findByRole("link", { name: "Owners to decide 3 waiting for a decision" });
      expect(link).toHaveAttribute("href", "/owner-questions");
      expect(within(link).getByText("3")).toBeInTheDocument();
      expect(link.textContent).toBe("Owners to decide 3");
    });

    test("where Toadie is not read nothing is asked about owners", async () => {
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/toadie", respond: { status: 200, body: { browserUrl: null, reading: { enabled: false } } } },
          { match: "/api/v1/overview", respond: { status: 200, body: overview() } },
        ]),
      );
      renderApp("/");
      await screen.findByRole("link", { name: "Tables" });
      await waitFor(() => expect(vi.mocked(fetch).mock.calls.map(([url]) => String(url))).toContain("/api/v1/toadie"));
      expect(vi.mocked(fetch).mock.calls.filter(([url]) => String(url).startsWith("/api/v1/owner-questions"))).toEqual([]);
      expect(screen.queryByRole("link", { name: /Owners to decide/ })).not.toBeInTheDocument();
    });

    test("its address opens the page also where Toadie is not read, and the menu does not offer it", async () => {
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/toadie", respond: { status: 200, body: { browserUrl: null, reading: { enabled: false } } } },
          { match: "/api/v1/owner-questions", respond: { status: 200, body: page([]) } },
          { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
        ]),
      );
      renderApp("/owner-questions");
      expect(
        await screen.findByText("Reading Toadie is switched off, so there is nothing to decide", undefined, { timeout: 5000 }),
      ).toBeInTheDocument();
      expect(screen.queryByRole("link", { name: "Owners to decide" })).not.toBeInTheDocument();
    });

    test("an admin session sees the Administration section with every leaf link addressable", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      renderApp("/");
      // Sections are labelled groups, never toggles — every leaf is in the DOM immediately.
      const admin = await screen.findByRole("group", { name: "Administration" });
      expect(within(admin).getByRole("link", { name: "Users" })).toHaveAttribute("href", "/users");
      expect(within(admin).getByRole("link", { name: "Feature flags" })).toHaveAttribute("href", "/feature-flags");
      expect(within(admin).getByRole("link", { name: "Integration clients" })).toHaveAttribute(
        "href",
        "/integration-clients",
      );
      expect(screen.queryByRole("button", { name: "Administration" })).not.toBeInTheDocument();
    });

    test("the account menu holds the Changelog link; the stamp links there and the trigger carries the dot", async () => {
      const user = userEvent.setup();
      renderApp("/");
      expect(await screen.findByTitle("Build version")).toHaveAttribute("href", "/changelog");
      // The what's-new dot rides the account-menu trigger while the version is unseen.
      expect(screen.getByTitle("What's new")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: /Account menu$/ }));
      expect(await screen.findByRole("menuitem", { name: /Changelog/ })).toHaveAttribute("href", "/changelog");
    });

    test("opening the changelog clears the what's-new dot immediately", async () => {
      const user = userEvent.setup();
      renderApp("/");
      await user.click(await screen.findByRole("button", { name: /Account menu$/ }));
      await user.click(await screen.findByRole("menuitem", { name: /Changelog/ }));
      // Explicit timeout — the Changelog chunk is lazy.
      expect(
        await screen.findByRole("heading", { level: 2, name: "Changelog" }, { timeout: 5000 }),
      ).toBeInTheDocument();
      await waitFor(() => expect(screen.queryByTitle("What's new")).not.toBeInTheDocument());
      expect(JSON.parse(localStorage.getItem("hypatia.changelog")!)).toEqual({
        seenVersion: APP_VERSION,
      });
    });

    test("shows no dot when the current version was already seen", async () => {
      localStorage.setItem("hypatia.changelog", JSON.stringify({ seenVersion: APP_VERSION }));
      renderApp("/");
      await screen.findByRole("heading", { level: 2, name: "Overview" });
      expect(screen.queryByTitle("What's new")).not.toBeInTheDocument();
    });

    describe("the count of suggestions that wait", () => {
      const serveCount = (respond: { status: number; body: unknown }) =>
        vi.stubGlobal(
          "fetch",
          mockFetch([
            { match: "/api/v1/suggestions", respond },
            { match: "/api/v1/overview", respond: { status: 200, body: overview() } },
          ]),
        );

      test("the Suggestions leaf carries the count, and its name says what it is", async () => {
        serveCount({ status: 200, body: { items: [], page: 1, pageSize: 1, total: 12 } });
        renderApp("/");
        const link = await screen.findByRole("link", { name: "Suggestions 12 waiting for a decision" });
        expect(link).toHaveAttribute("href", "/suggestions");
        expect(within(link).getByText("12")).toBeInTheDocument();
        // WCAG 2.5.3: what is seen ("Suggestions 12": two words, not "Suggestions12") is in the name, in that order.
        expect(link.textContent).toBe("Suggestions 12");
        expect(link.getAttribute("aria-label")).toContain(link.textContent);
      });

      test("the count is one request for the page of one waiting suggestion", async () => {
        serveCount({ status: 200, body: { items: [], page: 1, pageSize: 1, total: 3 } });
        renderApp("/");
        await screen.findByRole("link", { name: /^Suggestions 3 waiting/ });
        const urls = vi.mocked(fetch).mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/suggestions"));
        expect(urls).toEqual(["/api/v1/suggestions?status=PENDING&page=1&pageSize=1&sort=id"]);
      });

      test("the badge is a circle for one digit and a pill from two, so that two digits are not cut", async () => {
        serveCount({ status: 200, body: { items: [], page: 1, pageSize: 1, total: 9 } });
        const { unmount } = renderApp("/");
        const one = (await screen.findByRole("link", { name: "Suggestions 9 waiting for a decision" })).querySelector(".mantine-Badge-root");
        expect(one).toHaveAttribute("data-circle");
        unmount();
        serveCount({ status: 200, body: { items: [], page: 1, pageSize: 1, total: 12 } });
        renderApp("/");
        const two = (await screen.findByRole("link", { name: "Suggestions 12 waiting for a decision" })).querySelector(".mantine-Badge-root");
        expect(two).not.toHaveAttribute("data-circle");
      });

      test("a hundred and more read 99+", async () => {
        serveCount({ status: 200, body: { items: [], page: 1, pageSize: 1, total: 140 } });
        renderApp("/");
        const link = (await screen.findByText("99+")).closest("a");
        expect(link).toHaveAccessibleName("Suggestions 99+ waiting for a decision");
        expect(link?.textContent).toBe("Suggestions 99+");
      });

      test("no badge at zero", async () => {
        serveCount({ status: 200, body: { items: [], page: 1, pageSize: 1, total: 0 } });
        renderApp("/");
        const link = await screen.findByRole("link", { name: "Suggestions" });
        await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
        expect(link).toHaveAccessibleName("Suggestions");
        expect(within(link).queryByText("0")).not.toBeInTheDocument();
      });

      test("no badge and no error when the count cannot be fetched", async () => {
        serveCount({ status: 500, body: { title: "x" } });
        renderApp("/");
        const link = await screen.findByRole("link", { name: "Suggestions" });
        await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
        expect(link).toHaveAccessibleName("Suggestions");
        expect(screen.queryByRole("alert")).not.toBeInTheDocument();
      });
    });

    test("an unmatched URL renders the not-found page inside the shell", async () => {
      renderApp("/definitely/not-a-page");
      expect(
        await screen.findByRole("heading", { level: 2, name: "Page not found" }),
      ).toBeInTheDocument();
      // The Shell mounted around it — an unmatched URL must never render a blank document.
      expect(screen.getByText("Hypatia")).toBeInTheDocument();
      expect(screen.getByRole("link", { name: "Back to home" })).toHaveAttribute("href", "/");
    });

    describe("the telemetry panel", () => {
      const PANEL_KEY = "hypatia.viewSettings.telemetry.panelOpen";

      function stubTelemetry(current: unknown = currentFixture()) {
        const fetchMock = mockFetch([
          { match: "/api/v1/telemetry/current", respond: { status: 200, body: current } },
          { match: "/api/v1/telemetry/history", respond: { status: 200, body: historyFixture("memory", "24h", []) } },
          { match: "/api/v1/switches", respond: { status: 200, body: switches() } },
        ]);
        vi.stubGlobal("fetch", fetchMock);
        return fetchMock;
      }

      test("an admin opens it from the account menu (it lands in an aside), and closes it with its own button, which hands focus to the page", async () => {
        localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
        stubTelemetry();
        const user = userEvent.setup();
        renderApp("/changelog");
        await user.click(await screen.findByRole("button", { name: /Account menu$/ }));
        const item = await screen.findByRole("menuitem", { name: "Telemetry panel" });
        expect(item).not.toHaveAttribute("aria-current");
        await user.click(item);
        const aside = await screen.findByRole("complementary", { name: "Telemetry" });
        expect(await within(aside).findByRole("button", { name: "Memory" })).toHaveAttribute("aria-expanded", "true");
        expect(localStorage.getItem(PANEL_KEY)).toBe("true");
        await user.click(within(aside).getByRole("button", { name: "Close" }));
        await waitFor(() => expect(screen.queryByRole("complementary", { name: "Telemetry" })).not.toBeInTheDocument());
        expect(localStorage.getItem(PANEL_KEY)).toBe("false");
        expect(document.getElementById("main-content")).toHaveFocus();
      });

      test("a stored open flag never shows it to a regular user, and nothing is requested", async () => {
        localStorage.setItem(PANEL_KEY, "true");
        const fetchMock = stubTelemetry();
        renderApp("/changelog");
        await screen.findByRole("heading", { level: 2, name: "Changelog" });
        expect(screen.queryByRole("complementary", { name: "Telemetry" })).not.toBeInTheDocument();
        expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/telemetry/"))).toBe(false);
      });

      test("an admin with the flag stored finds it open after a reload", async () => {
        localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
        localStorage.setItem(PANEL_KEY, "true");
        stubTelemetry();
        renderApp("/changelog");
        expect(await screen.findByRole("complementary", { name: "Telemetry" })).toBeInTheDocument();
      });

      test("a render crash inside the panel keeps the page and offers Close panel, which clears the stored flag", async () => {
        localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
        localStorage.setItem(PANEL_KEY, "true");
        // A malformed answer (no processes) crashes the panel's render.
        stubTelemetry({ generatedAt: 1 });
        const consoleError = vi.spyOn(console, "error").mockImplementation(() => {});
        const user = userEvent.setup();
        try {
          renderApp("/changelog");
          const aside = await screen.findByRole("complementary", { name: "Telemetry" });
          expect(await within(aside).findByText("The telemetry panel stopped working")).toBeInTheDocument();
          // The shell around it survives.
          expect(screen.getByRole("heading", { level: 2, name: "Changelog" })).toBeInTheDocument();
          await user.click(within(aside).getByRole("button", { name: "Close panel" }));
          await waitFor(() => expect(screen.queryByRole("complementary", { name: "Telemetry" })).not.toBeInTheDocument());
          expect(localStorage.getItem(PANEL_KEY)).toBe("false");
        } finally {
          consoleError.mockRestore();
        }
      });
    });

    test("logout clears the session and lands on the login page", async () => {
      const user = userEvent.setup();
      renderApp("/");
      await user.click(await screen.findByRole("button", { name: /Account menu$/ }));
      await user.click(await screen.findByRole("menuitem", { name: "Sign out" }));
      await waitFor(() => expect(localStorage.getItem(TOKEN_KEY)).toBeNull());
      expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
      // The signed-out banner rides the flagSignedOut() handoff.
      expect(screen.getByText("You've been signed out.")).toBeInTheDocument();
    });
  });

  describe("when not authenticated", () => {
    test("a protected route redirects to the login page", async () => {
      vi.stubGlobal("fetch", vi.fn());
      renderApp("/");
      expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
    });

    test("a link with filters, opened signed out, comes back to the same filters after signing in", async () => {
      const fetchMock = mockFetch([
        { match: "/api/v1/login/options", respond: { status: 200, body: { sso: null } } },
        {
          method: "POST",
          match: "/api/v1/login",
          respond: { status: 200, body: { token: "t", expiresAt: 1, refreshToken: "r", refreshExpiresAt: 2, userId: 7, roles: [] } },
        },
        { match: /\/api\/v1\/assets\?/, respond: () => jsonResponse(200, page([asset({ id: 20, kind: "COLUMN", name: "email" })])) },
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification()] } } },
        { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [] } } },
      ]);
      vi.stubGlobal("fetch", fetchMock);
      const view = renderApp("/columns?databaseId=1&classification=gdpr&sort=-name");
      await screen.findByRole("heading", { name: "Sign in" });
      await userEvent.type(screen.getByLabelText("Email"), "user@test.example");
      await userEvent.type(screen.getByLabelText("Password"), "correct-horse");
      await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
      expect(await screen.findByRole("heading", { level: 2, name: "Columns" })).toBeInTheDocument();
      await waitFor(() => {
        const listed = fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x")).filter((url) => url.pathname === "/api/v1/assets" && url.searchParams.get("kind") === "COLUMN");
        expect(listed.at(-1)?.searchParams.get("databaseId")).toBe("1");
        expect(listed.at(-1)?.searchParams.getAll("classification")).toEqual(["gdpr"]);
        expect(listed.at(-1)?.searchParams.get("sort")).toBe("-name");
      });
      // What the link said is what the person is still looking at, and none of it was remembered by being opened.
      expect(localStorage.getItem("hypatia.viewSettings.columns.filter.databaseId")).toBeNull();
      view.unmount();
    });

    test("the login page renders directly at /login", async () => {
      vi.stubGlobal("fetch", vi.fn());
      renderApp("/login");
      expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
      expect(screen.getByText("Hypatia")).toBeInTheDocument();
    });
  });
});
