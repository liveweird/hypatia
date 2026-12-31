import { Suspense } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, renderWithProviders, screen, waitFor } from "../test/render";
import { Route, Routes, useLocation } from "react-router-dom";
import { RedirectIfAuthed } from "../auth";
import i18n from "../i18n";
import { jsonResponse } from "../test/http";
import Login from "./Login";

const SESSION = {
  token: "access-1",
  expiresAt: 1,
  refreshToken: "refresh-1",
  refreshExpiresAt: 2,
  userId: 7,
  roles: [],
};

const OPTIONS_URL = "/api/v1/login/options";

describe("Login", () => {
  // The page reads the public login options on mount; that read is answered apart from the
  // queued `fetchMock()` responses so the tests below keep scripting only their own requests.
  let optionsResponse: () => Response | Promise<Response>;
  const apiMock = vi.fn();

  beforeEach(() => {
    optionsResponse = () => jsonResponse(200, { sso: null });
    apiMock.mockReset();
    vi.stubGlobal("fetch", (url: string, init?: RequestInit) =>
      url === OPTIONS_URL ? Promise.resolve(optionsResponse()) : (apiMock(url, init) as Promise<Response>),
    );
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    sessionStorage.clear();
    localStorage.clear();
  });

  const fetchMock = () => apiMock;

  async function submit(email = "user@test.example", password = "correct-horse") {
    const user = userEvent.setup();
    await user.type(screen.getByLabelText("Email"), email);
    await user.type(screen.getByLabelText("Password"), password);
    await user.click(screen.getByRole("button", { name: "Sign in" }));
  }

  function LocationProbe() {
    const location = useLocation();
    return <output data-testid="location">{location.pathname + location.search + location.hash}</output>;
  }

  test("returning from the identity provider's sign-out shows the signed-out banner once", async () => {
    // The flag the sign-out persisted before leaving the SPA; a fresh page load has no in-memory one.
    sessionStorage.setItem("hypatia.signedOut", "1");
    const { unmount } = renderWithProviders(<Login />, { route: "/login" });
    expect(screen.getByText("You've been signed out.")).toBeInTheDocument();
    expect(sessionStorage.getItem("hypatia.signedOut")).toBeNull();
    unmount();

    renderWithProviders(<Login />, { route: "/login" });
    expect(screen.queryByText("You've been signed out.")).not.toBeInTheDocument();
  });

  test("the signed-out banner survives a first drawing that React throws away", async () => {
    sessionStorage.setItem("hypatia.signedOut", "1");
    // A neighbour that is not ready: React drops what it drew of the page so far and draws all of it again later. A busy machine
    // does the same by interrupting.
    let ready = () => {};
    let waiting: Promise<void> | null = new Promise((resolve) => {
      ready = () => {
        waiting = null;
        resolve();
      };
    });
    function Late() {
      if (waiting !== null) throw waiting; // how a component suspends
      return null;
    }
    renderWithProviders(
      <Suspense fallback="loading">
        <Login />
        <Late />
      </Suspense>,
      { route: "/login" },
    );
    expect(screen.getByText("loading")).toBeInTheDocument();
    await act(async () => ready());
    expect(await screen.findByText("You've been signed out.")).toBeInTheDocument();
    expect(sessionStorage.getItem("hypatia.signedOut")).toBeNull();
  });

  test("client-side validation blocks an empty submit without a request", async () => {
    renderWithProviders(<Login />, { route: "/login" });
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Sign in" }));
    expect(await screen.findByText("Enter a valid email")).toBeInTheDocument();
    expect(screen.getByText("Password is required")).toBeInTheDocument();
    expect(fetchMock()).not.toHaveBeenCalled();
  });

  test("a successful login persists the session", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
    renderWithProviders(<Login />, { route: "/login" });
    await submit();
    await waitFor(() => expect(localStorage.getItem("hypatia.auth.token")).toBe("access-1"));
  });

  test("a successful login restores pathname, search, and hash", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
    renderWithProviders(
      <><Login /><LocationProbe /></>,
      { route: { pathname: "/login", state: { from: { pathname: "/users", search: "?role=_team", hash: "#quality" } } } },
    );
    await submit();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/users?role=_team#quality"));
  });

  test("a successful login refuses an external return location", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
    renderWithProviders(
      <><Login /><LocationProbe /></>,
      { route: { pathname: "/login", state: { from: { pathname: "//example.invalid/steal" } } } },
    );
    await submit();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/$/));
  });

  test("401 shows the invalid-credentials message", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(401, { title: "Unauthorized", status: 401 }));
    renderWithProviders(<Login />, { route: "/login" });
    await submit();
    expect(await screen.findByText("Invalid email or password")).toBeInTheDocument();
  });

  test("429 shows the lockout message", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(429, { title: "Too Many Requests", status: 429 }));
    renderWithProviders(<Login />, { route: "/login" });
    await submit();
    expect(await screen.findByText("Too many sign-in attempts. Try again shortly.")).toBeInTheDocument();
  });

  test("an unexpected status shows the generic status message", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(500, { title: "Internal Server Error", status: 500 }));
    renderWithProviders(<Login />, { route: "/login" });
    await submit();
    expect(await screen.findByText("Login failed (500)")).toBeInTheDocument();
  });

  test("a network failure shows the generic connectivity message", async () => {
    fetchMock().mockRejectedValueOnce(new Error("offline"));
    renderWithProviders(<Login />, { route: "/login" });
    await submit();
    expect(
      await screen.findByText("Login failed. Check your connection and try again."),
    ).toBeInTheDocument();
  });

  test("an MFA challenge switches to the code step; the verified code signs in", async () => {
    fetchMock()
      .mockResolvedValueOnce(
        jsonResponse(200, { mfaRequired: true, challengeId: "ch-9", expiresAt: 99 }),
      )
      .mockResolvedValueOnce(
        jsonResponse(200, {
          token: "t", expiresAt: 1, refreshToken: "r", refreshExpiresAt: 2, userId: 7,
          roles: [], disabledFeatures: [], language: "en",
        }),
      );
    const user = userEvent.setup();
    renderWithProviders(
      <><Login /><LocationProbe /></>,
      { route: { pathname: "/login", state: { from: { pathname: "/files", search: "?file=123", hash: "#yaml" } } } },
    );
    await submit();

    // The card switched to the PIN step — no session yet.
    expect(await screen.findByText("Enter your sign-in code")).toBeInTheDocument();
    expect(localStorage.getItem("hypatia.auth.token")).toBeNull();

    const pin = screen.getAllByRole("textbox");
    for (let i = 0; i < 6; i += 1) await user.type(pin[i], String(i + 1));
    await user.click(screen.getByRole("button", { name: "Verify code" }));

    await waitFor(() => expect(localStorage.getItem("hypatia.auth.token")).toBe("t"));
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/files?file=123#yaml"));
    const [url, init] = fetchMock().mock.calls.at(-1)!;
    expect(url).toBe("/api/v1/login/mfa");
    expect(JSON.parse((init as { body: string }).body)).toEqual({
      challengeId: "ch-9",
      code: "123456",
    });
  });

  test("a wrong code shows the invalid-code message and stays on the PIN step", async () => {
    fetchMock()
      .mockResolvedValueOnce(
        jsonResponse(200, { mfaRequired: true, challengeId: "ch-9", expiresAt: 99 }),
      )
      .mockResolvedValueOnce(jsonResponse(401, { title: "Unauthorized", status: 401 }));
    const user = userEvent.setup();
    renderWithProviders(<Login />, { route: "/login" });
    await submit();
    await screen.findByText("Enter your sign-in code");

    const pin = screen.getAllByRole("textbox");
    for (let i = 0; i < 6; i += 1) await user.type(pin[i], "0");
    await user.click(screen.getByRole("button", { name: "Verify code" }));

    expect(
      await screen.findByText("That code is invalid or has expired. Sign in again to get a new one."),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Verify code" })).toBeInTheDocument();
  });

  test("links to the self-service password reset", () => {
    renderWithProviders(<Login />, { route: "/login" });
    expect(screen.getByRole("link", { name: /forgot password/i })).toHaveAttribute(
      "href",
      "/reset-password",
    );
  });

  describe("single sign-on", () => {
    function stubAssign() {
      const assign = vi.fn();
      vi.stubGlobal("location", { ...window.location, assign });
      return assign;
    }

    test("shows the provider button above the password form when the options enable SSO", async () => {
      optionsResponse = () => jsonResponse(200, { sso: { label: "Okta" } });
      renderWithProviders(<Login />, { route: "/login" });
      const button = await screen.findByRole("button", { name: "Sign in with Okta" });
      expect(screen.getByText("or")).toBeInTheDocument();
      const email = screen.getByLabelText("Email");
      expect(button.compareDocumentPosition(email) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
      expect(screen.getByRole("link", { name: /forgot password/i })).toBeInTheDocument();
    });

    test("shows no button when SSO is off", async () => {
      renderWithProviders(<Login />, { route: "/login" });
      await waitFor(() => expect(screen.getByLabelText("Email")).toBeInTheDocument());
      expect(screen.queryByRole("button", { name: /sign in with/i })).not.toBeInTheDocument();
      expect(screen.queryByText("or")).not.toBeInTheDocument();
    });

    test("a failed options read hides the button and leaves the password form working", async () => {
      optionsResponse = () => jsonResponse(500, { title: "boom", status: 500 });
      fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
      renderWithProviders(<Login />, { route: "/login" });
      await submit();
      await waitFor(() => expect(localStorage.getItem("hypatia.auth.token")).toBe("access-1"));
      expect(screen.queryByRole("button", { name: /sign in with/i })).not.toBeInTheDocument();
    });

    test("clicking stores the return location and navigates to the start URL", async () => {
      const assign = stubAssign();
      optionsResponse = () => jsonResponse(200, { sso: { label: "Okta" } });
      renderWithProviders(<Login />, {
        route: { pathname: "/login", state: { from: { pathname: "/users", search: "?role=_team", hash: "#q" } } },
      });
      await userEvent.click(await screen.findByRole("button", { name: "Sign in with Okta" }));
      expect(assign).toHaveBeenCalledWith("/api/v1/login/sso/start");
      expect(JSON.parse(sessionStorage.getItem("hypatia.sso.returnTo")!)).toEqual({
        pathname: "/users", search: "?role=_team", hash: "#q",
      });
    });

    test("clicking without a protected-route origin stores nothing", async () => {
      const assign = stubAssign();
      sessionStorage.setItem("hypatia.sso.returnTo", JSON.stringify({ pathname: "/stale" }));
      optionsResponse = () => jsonResponse(200, { sso: { label: "Okta" } });
      renderWithProviders(<Login />, { route: "/login" });
      await userEvent.click(await screen.findByRole("button", { name: "Sign in with Okta" }));
      expect(assign).toHaveBeenCalledWith("/api/v1/login/sso/start");
      expect(sessionStorage.getItem("hypatia.sso.returnTo")).toBeNull();
    });

    test.each([
      ["cancelled", /sign-in was cancelled/i],
      ["expired", /took too long and expired/i],
      ["failed", /single sign-on failed/i],
      ["not_allowed", /cannot sign in through single sign-on\. If you have a password, use it/i],
      ["something_new", /single sign-on failed/i],
    ])("#sso_error=%s renders its alert and strips the fragment", async (code, message) => {
      renderWithProviders(<><Login /><LocationProbe /></>, { route: `/login#sso_error=${code}` });
      expect(await screen.findByText(message)).toBeInTheDocument();
      await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login$/));
    });

    test("the refusal of an account reads for a person who has none, in Polish too", async () => {
      await i18n.changeLanguage("pl");
      try {
        renderWithProviders(<Login />, { route: "/login#sso_error=not_allowed" });
        expect(await screen.findByText(/^Nie możesz zalogować się przez SSO\. Jeśli masz hasło, użyj go/)).toBeInTheDocument();
      } finally {
        await i18n.changeLanguage("en");
      }
    });

    describe("a test sign-in that ends here", () => {
      const remember = (userId: number, at = Date.now()) =>
        sessionStorage.setItem("hypatia.sso.test", JSON.stringify({ userId, at }));

      function signedIn() {
        localStorage.setItem("hypatia.auth.token", "access-1");
        localStorage.setItem("hypatia.auth.userId", "7");
      }

      function arrive(route = "/login#sso_error=failed") {
        renderWithProviders(
          <>
            <Routes>
              <Route path="/login" element={<RedirectIfAuthed><Login /></RedirectIfAuthed>} />
              <Route path="*" element={null} />
            </Routes>
            <LocationProbe />
          </>,
          { route },
        );
        return screen.getByTestId("location");
      }

      test.each(["failed", "expired"])(
        "is reported on the Settings page to the administrator who started it (#sso_error=%s)",
        async (code) => {
          signedIn();
          remember(7);
          const location = arrive(`/login#sso_error=${code}`);
          await waitFor(() => expect(location).toHaveTextContent(/^\/settings#sso_test=not_returned$/));
          // The card that reports it forgets the memory, so this only reads.
          expect(sessionStorage.getItem("hypatia.sso.test")).not.toBeNull();
        },
      );

      test.each<[string, () => void]>([
        ["nothing is remembered", () => {}],
        ["another account started it", () => remember(8)],
        ["it was started more than an hour ago", () => remember(7, Date.now() - 61 * 60 * 1000)],
        ["what is remembered cannot be read", () => sessionStorage.setItem("hypatia.sso.test", "{")],
      ])("goes home as before when %s", async (_what, arrange) => {
        signedIn();
        arrange();
        const location = arrive();
        await waitFor(() => expect(location).toHaveTextContent(/^\/$/));
      });

      test("goes home as before without a failure in the address", async () => {
        signedIn();
        remember(7);
        const location = arrive("/login");
        await waitFor(() => expect(location).toHaveTextContent(/^\/$/));
      });

      test("tells a browser that is signed out the failure of a sign-in, and nothing else", async () => {
        remember(7);
        const location = arrive();
        expect(await screen.findByText(/single sign-on failed/i)).toBeInTheDocument();
        await waitFor(() => expect(location).toHaveTextContent(/^\/login$/));
      });

      test("is forgotten when a sign-in is begun", async () => {
        stubAssign();
        remember(7);
        optionsResponse = () => jsonResponse(200, { sso: { label: "Okta" } });
        renderWithProviders(<Login />, { route: "/login" });
        await userEvent.click(await screen.findByRole("button", { name: "Sign in with Okta" }));
        expect(sessionStorage.getItem("hypatia.sso.test")).toBeNull();
      });
    });

    test("stripping the error fragment keeps the protected-route origin for the next sign-in", async () => {
      renderWithProviders(
        <><Login /><LocationProbe /></>,
        { route: { pathname: "/login", hash: "#sso_error=cancelled", state: { from: { pathname: "/files" } } } },
      );
      await screen.findByText(/sign-in was cancelled/i);
      fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
      await submit();
      await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/files$/));
    });
  });
});
