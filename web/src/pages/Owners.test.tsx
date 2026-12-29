import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import { QueryClient } from "@tanstack/react-query";
import Owners from "./Owners";
import type { Owner } from "../api/owners";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

function owner(overrides: Partial<Owner> = {}): Owner {
  return {
    id: 1,
    key: "payments-squad",
    name: "Payments squad",
    contact: "#payments",
    description: "Answers for the billing databases",
    assetCount: 4,
    toadieTeam: null,
    ...overrides,
  };
}

const PAYMENTS = owner();
const RETAIL = owner({ id: 2, key: "retail-tribe", name: "Retail tribe", contact: null, description: null, assetCount: 1 });

function renderPage(queryClient?: QueryClient) {
  return renderWithProviders(
    <Routes>
      <Route path="/owners" element={<Owners />} />
      <Route path="/" element={<div data-testid="home" />} />
    </Routes>,
    { route: "/owners", queryClient },
  );
}

describe("Owners page", () => {
  beforeEach(() => {
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a non-admin is sent home without a request", () => {
    localStorage.setItem(ROLES_KEY, "[]");
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderPage();
    expect(screen.getByTestId("home")).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("lists the owners with key, contact as plain text, description and usage", async () => {
    const markup = owner({ id: 3, key: "markup", name: "Markup", contact: "<b>bold</b>", description: null, assetCount: 0 });
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS, RETAIL, markup] } } }]));
    renderPage();

    const table = await screen.findByRole("table", { name: "Owners" });
    expect(within(table).getByText("Payments squad")).toBeInTheDocument();
    expect(within(table).getByText("payments-squad")).toBeInTheDocument();
    expect(within(table).getByText("#payments")).toBeInTheDocument();
    expect(within(table).getByText("Answers for the billing databases")).toBeInTheDocument();
    expect(within(table).getByText("4 assets")).toBeInTheDocument();
    expect(within(table).getByText("1 asset")).toBeInTheDocument();
    expect(within(table).getByText("<b>bold</b>")).toBeInTheDocument();
    expect(table.querySelector("b")).toBeNull();
  });

  test("an empty list says what owners are for, and a load failure is reported", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 200, body: { items: [] } } }]));
    const { unmount } = renderPage();
    expect(await screen.findByText("No owners yet")).toBeInTheDocument();
    expect(screen.getByText(/the team that answers for a database, schema or table/)).toBeInTheDocument();
    unmount();
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 500, body: {} } }]));
    renderPage();
    expect(await screen.findByText("Failed to load owners")).toBeInTheDocument();
  });

  test("adding sends the form, and a duplicate key or name is a 409 message", async () => {
    let body: unknown = null;
    let conflict = true;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        {
          method: "POST",
          match: "/api/v1/owners",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return conflict ? jsonResponse(409, { status: 409 }) : jsonResponse(201, RETAIL);
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "New owner" }));
    const dialog = await screen.findByRole("dialog");
    const submit = within(dialog).getByRole("button", { name: "Create" });
    expect(submit).toBeDisabled();
    await user.type(within(dialog).getByLabelText(/^Key/), "Bad Key");
    expect(within(dialog).getByText(/Use lowercase letters and digits/)).toBeInTheDocument();
    await user.clear(within(dialog).getByLabelText(/^Key/));
    await user.type(within(dialog).getByLabelText(/^Key/), "retail-tribe");
    await user.type(within(dialog).getByLabelText(/^Name/), "  Retail tribe ");
    await user.type(within(dialog).getByLabelText(/^Contact/), "retail@example.test");
    await user.click(submit);

    expect(await within(dialog).findByText(/Another owner already has this key or name/)).toBeInTheDocument();
    expect(body).toEqual({ key: "retail-tribe", name: "Retail tribe", contact: "retail@example.test", description: null });
    conflict = false;
    await user.click(submit);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("editing puts the row's id and clears a blank contact", async () => {
    let url = "";
    let body: unknown = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        {
          method: "PUT",
          match: "/api/v1/owners/1",
          respond: (u, init) => {
            url = u;
            body = JSON.parse(String(init?.body));
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit Payments squad" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByLabelText(/^Key/)).toHaveValue("payments-squad");
    expect(within(dialog).getByLabelText(/^Contact/)).toHaveValue("#payments");
    await user.clear(within(dialog).getByLabelText(/^Contact/));
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(url).toBe("/api/v1/owners/1"));
    expect(body).toEqual({
      key: "payments-squad",
      name: "Payments squad",
      contact: null,
      description: "Answers for the billing databases",
    });
  });

  test("deleting an owner in use is refused with an explanation", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        { method: "DELETE", match: "/api/v1/owners/1", respond: { status: 409, body: { status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Delete Payments squad" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(await within(dialog).findByText(/Assets still have this owner/)).toBeInTheDocument();
  });

  test("a deleted owner is gone from the refreshed list", async () => {
    let items = [PAYMENTS, RETAIL];
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: () => jsonResponse(200, { items }) },
        {
          method: "DELETE",
          match: "/api/v1/owners/1",
          respond: () => {
            items = [RETAIL];
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Delete Payments squad" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(screen.queryByText("Payments squad")).not.toBeInTheDocument());
    expect(screen.getByText("Retail tribe")).toBeInTheDocument();
  });

  test("a deleted owner makes the cached assets, graph and query vocabulary stale, since they show or offer the owner", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } },
        { method: "DELETE", match: "/api/v1/owners/1", respond: new Response(null, { status: 204 }) },
      ]),
    );
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["assets", "detail", 10], { asset: { owner: { id: 1 } } });
    // The graph's nodes name an owner, and the query vocabulary offers the owners' keys.
    queryClient.setQueryData(["graph", "TABLE"], { nodes: [] });
    queryClient.setQueryData(["queries", "vocabulary"], { labels: [] });
    const user = userEvent.setup();
    renderPage(queryClient);
    await user.click(await screen.findByRole("button", { name: "Delete Payments squad" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(queryClient.getQueryState(["assets", "detail", 10])?.isInvalidated).toBe(true));
    expect(queryClient.getQueryState(["graph", "TABLE"])?.isInvalidated).toBe(true);
    expect(queryClient.getQueryState(["queries", "vocabulary"])?.isInvalidated).toBe(true);
  });

  test("closing the form returns the focus to the button that opened it, and a new opening starts fresh", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/owners", respond: { status: 200, body: { items: [PAYMENTS] } } }]));
    const user = userEvent.setup();
    renderPage();
    const add = await screen.findByRole("button", { name: "New owner" });
    await user.click(add);
    let dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByLabelText(/^Key/), "left-over");
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(add).toHaveFocus());
    await user.click(add);
    dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByLabelText(/^Key/)).toHaveValue("");
  });
});
