import { afterEach, describe, expect, test, vi } from "vitest";
import { act } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import { QueryClient } from "@tanstack/react-query";
import { renderWithProviders, screen } from "./test/render";
import {
  RedirectIfAuthed,
  RequireAuth,
  bindQueryCacheToAuthBoundary,
  flagSignedOut,
  forgetSignedOut,
  isSignedOutFlagged,
  persistSignedOutFlag,
  notifyAuthChange,
} from "./auth";

const TOKEN_KEY = "hypatia.auth.token";

function Secret() {
  const location = useLocation();
  return <div>secret page <output>{location.pathname + location.search + location.hash}</output></div>;
}

function TestRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
      <Route element={<RequireAuth />}>
        <Route path="/secret" element={<Secret />} />
        <Route path="/items/view" element={<Secret />} />
        <Route path="/items/:group/:name" element={<Secret />} />
      </Route>
    </Routes>
  );
}

describe("route guards", () => {
  afterEach(() => sessionStorage.clear());

  test("RequireAuth redirects an anonymous visitor to /login", () => {
    renderWithProviders(<TestRoutes />, { route: "/secret" });
    expect(screen.getByText("login page")).toBeInTheDocument();
  });

  test("restores the complete internal deep link after authentication", () => {
    renderWithProviders(<TestRoutes />, { route: "/secret?group=_team#quality-probe" });
    expect(screen.getByText("login page")).toBeInTheDocument();

    act(() => {
      localStorage.setItem(TOKEN_KEY, "token");
      notifyAuthChange();
    });

    expect(screen.getByText("secret page")).toBeInTheDocument();
    expect(screen.getByText("/secret?group=_team#quality-probe")).toBeInTheDocument();
  });

  // Deep links may carry hostile characters in the path or the query: they must come back byte for byte.
  test.each([
    ["the encoded path form", "/items/service/it%27s%2B1%3D2%3A3%40x"],
    ["a trailing-dot name", "/items/service/v1%2E"],
    ["a name with an encoded slash, as the page Toadie opens has it", "/items/service/team%2Fpayments"],
    ["a trailing dot as Toadie writes it", "/items/service/v1."],
    ["the query form", "/items/view?group=repository&name=org%2Frepo%5Cx%27s"],
  ])("restores %s verbatim after authentication", (_name, link) => {
    renderWithProviders(<TestRoutes />, { route: link });
    expect(screen.getByText("login page")).toBeInTheDocument();

    act(() => {
      localStorage.setItem(TOKEN_KEY, "token");
      notifyAuthChange();
    });

    expect(screen.getByText("secret page")).toBeInTheDocument();
    expect(screen.getByText(link)).toBeInTheDocument();
  });

  test("RequireAuth renders the outlet for an authenticated visitor", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(<TestRoutes />, { route: "/secret" });
    expect(screen.getByText("secret page")).toBeInTheDocument();
  });

  test("RedirectIfAuthed bounces an authenticated visitor off /login", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(
      <Routes>
        <Route path="/" element={<div>home page</div>} />
        <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
      </Routes>,
      { route: "/login" },
    );
    expect(screen.getByText("home page")).toBeInTheDocument();
  });

  test("the signed-out flag can be read again until it is forgotten", () => {
    flagSignedOut();
    expect(isSignedOutFlagged()).toBe(true);
    expect(isSignedOutFlagged()).toBe(true);
    forgetSignedOut();
    expect(isSignedOutFlagged()).toBe(false);
  });

  test("a flag persisted by an earlier page counts until it is forgotten, and is removed then", () => {
    // The page that left for the provider wrote its own mark; this document's differs.
    sessionStorage.setItem("hypatia.signedOut", "an-earlier-page");
    expect(isSignedOutFlagged()).toBe(true);
    forgetSignedOut();
    expect(sessionStorage.getItem("hypatia.signedOut")).toBeNull();
    expect(isSignedOutFlagged()).toBe(false);
  });

  test("the leaving page never eats the flag it persisted for the returning one", () => {
    flagSignedOut();
    persistSignedOutFlag();
    // The SPA's own redirect to /login may render Login more than once before the page unloads.
    expect(isSignedOutFlagged()).toBe(true);
    forgetSignedOut();
    expect(isSignedOutFlagged()).toBe(false);
    forgetSignedOut();
    expect(sessionStorage.getItem("hypatia.signedOut")).not.toBeNull();
    sessionStorage.removeItem("hypatia.signedOut");
  });

  test("forgetting removes the page's own flag and an earlier page's together, so that no second banner follows", () => {
    flagSignedOut();
    sessionStorage.setItem("hypatia.signedOut", "an-earlier-page");
    forgetSignedOut();
    expect(isSignedOutFlagged()).toBe(false);
    expect(sessionStorage.getItem("hypatia.signedOut")).toBeNull();
  });

  test("blocked storage reads as no flag and never throws", () => {
    const blocked = () => {
      throw new Error("blocked");
    };
    vi.stubGlobal("sessionStorage", { getItem: blocked, setItem: blocked, removeItem: blocked });
    try {
      expect(() => persistSignedOutFlag()).not.toThrow();
      expect(isSignedOutFlagged()).toBe(false);
      expect(() => forgetSignedOut()).not.toThrow();
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe("bindQueryCacheToAuthBoundary", () => {
  test("clears the query cache when the auth lifecycle fires, and stops once unsubscribed", () => {
    const client = new QueryClient();
    client.setQueryData(["thing"], { hello: "world" });
    expect(client.getQueryData(["thing"])).toEqual({ hello: "world" });

    const unsubscribe = bindQueryCacheToAuthBoundary(client);
    notifyAuthChange();
    expect(client.getQueryData(["thing"])).toBeUndefined();

    unsubscribe();
    client.setQueryData(["thing"], { hello: "again" });
    notifyAuthChange();
    expect(client.getQueryData(["thing"])).toEqual({ hello: "again" });
  });
});
