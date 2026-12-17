import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import IntegrationClients from "./IntegrationClients";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

// The real text colours are `light-dark(...)`, which the test DOM drops: plain ones stand in, one per colour, so that a badge that
// does not take its text colour from `BADGE_TEXT` (as the others of the app do) shows as the theme's own.
vi.mock("../utils/badgeText", () => ({
  BADGE_TEXT: { teal: "rgb(1, 2, 3)", orange: "rgb(4, 5, 6)", red: "rgb(7, 8, 9)", gray: "rgb(10, 11, 12)" },
}));

const client = (id: number, name: string, scope: string, revoked = false) => ({
  id,
  name,
  createdAt: 1_700_000_000_000,
  createdByName: "Ada Admin",
  lastUsedAt: null,
  revoked,
  scope,
});

describe("IntegrationClients badges", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    const items = [client(1, "reader", "read"), client(2, "writer", "write", true), client(3, "truster", "trusted"), client(4, "from-the-future", "future")];
    vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(jsonResponse(200, { items, page: 1, pageSize: 20, total: items.length }))));
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const textColour = (row: HTMLElement, label: string) => within(row).getByText(label).closest<HTMLElement>(".mantine-Badge-root")!.style.color;

  test("the status and the scope badges read in the text colour of the app's badges", async () => {
    renderWithProviders(<IntegrationClients />);
    const row = (name: string) => screen.getByText(name).closest("tr")!;
    await screen.findByText("reader");
    expect(textColour(row("reader"), "Active")).toBe("rgb(1, 2, 3)");
    expect(textColour(row("reader"), "Read")).toBe("rgb(10, 11, 12)");
    expect(textColour(row("writer"), "Revoked")).toBe("rgb(10, 11, 12)");
    expect(textColour(row("writer"), "Write, with approval")).toBe("rgb(10, 11, 12)");
    expect(textColour(row("truster"), "Write, without approval")).toBe("rgb(4, 5, 6)");
    expect(textColour(row("from-the-future"), "future")).toBe("rgb(10, 11, 12)");
  });
});
