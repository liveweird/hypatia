import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { screen } from "@testing-library/react";
import Suggestions from "./Suggestions";
import { page } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { suggestion } from "../test/suggestionFixtures";

describe("Suggestions page: the mail about waiting suggestions", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "7");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("the person's own switch is on the page, after the list and not among its actions", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page([suggestion()])) },
        { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
        {
          match: "/api/v1/users/7",
          respond: {
            status: 200,
            body: { id: 7, name: "Alice", email: "a@b.c", roles: [], disabledFeatures: [], language: "en", sso: false, hasPassword: true, suggestionMail: true },
          },
        },
        { match: "/api/v1/login/options", respond: { status: 200, body: { sso: null, mailEnabled: true } } },
      ]),
    );
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const toggle = await screen.findByRole("switch", { name: "Email me when suggestions are waiting" });
    expect(toggle).toBeChecked();
    const table = screen.getAllByRole("table")[0];
    expect(table.compareDocumentPosition(toggle) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  });
});
