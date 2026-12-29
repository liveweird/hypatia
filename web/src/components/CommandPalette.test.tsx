import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { Route, Routes, useLocation } from "react-router-dom";
import { mockFetch } from "../test/http";
import { renderWithProviders, screen } from "../test/render";
import CommandPalette from "./CommandPalette";
import { palette } from "../utils/commandPalette";

function Probe() {
  const { pathname } = useLocation();
  return <p>at {pathname}</p>;
}

/** The one thing the palette asks: whether Toadie is read. */
const toadie = (read: boolean) =>
  vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/toadie", respond: { status: 200, body: { browserUrl: null, reading: { enabled: read } } } }]));

function renderPalette() {
  return renderWithProviders(
    <>
      <CommandPalette />
      <Routes>
        <Route path="*" element={<Probe />} />
      </Routes>
    </>,
  );
}

describe("CommandPalette", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    toadie(false);
  });

  afterEach(() => {
    palette.close();
    localStorage.clear();
    vi.unstubAllGlobals();
  });

  test("the header trigger opens the palette listing the session's pages", async () => {
    const user = userEvent.setup();
    renderPalette();
    await user.click(screen.getByRole("button", { name: /jump to a page/i }));
    expect(await screen.findByRole("button", { name: /Change password/ })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Changelog/ })).toBeInTheDocument();
    // A regular session never sees the admin pages or actions.
    expect(screen.queryByRole("button", { name: /Users/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /New user/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Owners to decide/ })).not.toBeInTheDocument();
  });

  test("where Toadie is read, the palette offers the owners to decide", async () => {
    toadie(true);
    const user = userEvent.setup();
    renderPalette();
    await user.click(screen.getByRole("button", { name: /jump to a page/i }));
    await user.click(await screen.findByRole("button", { name: /Owners to decide/ }));
    expect(await screen.findByText("at /owner-questions")).toBeInTheDocument();
  });

  test("an admin session's palette includes the Administration pages and the new-user action, and a pick navigates", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    const user = userEvent.setup();
    renderPalette();
    await user.click(screen.getByRole("button", { name: /jump to a page/i }));
    expect(await screen.findByRole("button", { name: /Feature flags/ })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Integration clients/ })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /New user/ }));
    expect(await screen.findByText("at /users/new")).toBeInTheDocument();
  });

  test("a page pick navigates and closes the palette", async () => {
    const user = userEvent.setup();
    renderPalette();
    await user.click(screen.getByRole("button", { name: /jump to a page/i }));
    await user.click(await screen.findByRole("button", { name: /Change password/ }));
    expect(await screen.findByText("at /change-password")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Changelog/ })).not.toBeInTheDocument();
  });

  test("the palette says so when nothing matches", async () => {
    const user = userEvent.setup();
    renderPalette();
    await user.click(screen.getByRole("button", { name: /jump to a page/i }));
    await user.type(await screen.findByPlaceholderText(/jump to a page/i), "zzzzzz");
    expect(await screen.findByText("Nothing found")).toBeInTheDocument();
  });

  describe("the telemetry action", () => {
    test("an admin's palette has it; it toggles the panel flag and says what it will do", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      const user = userEvent.setup();
      renderPalette();
      palette.open();
      await user.click(await screen.findByRole("button", { name: /Show telemetry panel/ }));
      expect(localStorage.getItem("hypatia.viewSettings.telemetry.panelOpen")).toBe("true");
      palette.open();
      await user.click(await screen.findByRole("button", { name: /Hide telemetry panel/ }));
      expect(localStorage.getItem("hypatia.viewSettings.telemetry.panelOpen")).toBe("false");
    });

    test("it is found by its keywords, not only its label", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      const user = userEvent.setup();
      renderPalette();
      palette.open();
      await user.type(await screen.findByPlaceholderText(/jump to a page/i), "vitals");
      expect(await screen.findByRole("button", { name: /Show telemetry panel/ })).toBeInTheDocument();
    });

    test("a regular session's palette has no telemetry action", async () => {
      renderPalette();
      palette.open();
      await screen.findByRole("button", { name: /Change password/ });
      expect(screen.queryByRole("button", { name: /telemetry/i })).not.toBeInTheDocument();
    });
  });
});
