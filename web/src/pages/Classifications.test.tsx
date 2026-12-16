import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import Classifications from "./Classifications";
import { classification } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { QueryClient } from "@tanstack/react-query";
import { QUERY_VOCABULARY_KEY } from "../api/queries";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

const GDPR = classification();
const SECRET = classification({
  id: 2,
  key: "secret",
  name: "Secret",
  category: "CONFIDENTIALITY",
  description: null,
  color: "red",
  position: 1,
  assetCount: 1,
});

function renderPage(queryClient?: QueryClient) {
  return renderWithProviders(
    <Routes>
      <Route path="/classifications" element={<Classifications />} />
      <Route path="/" element={<div data-testid="home" />} />
    </Routes>,
    { route: "/classifications", queryClient },
  );
}

// The query vocabulary offers the live classification keys; seeded so that only an invalidation can touch it.
function clientWithVocabulary() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  queryClient.setQueryData(QUERY_VOCABULARY_KEY, { labels: [], relationships: [] });
  return queryClient;
}
const vocabularyStale = (queryClient: QueryClient) => queryClient.getQueryState(QUERY_VOCABULARY_KEY)?.isInvalidated === true;

describe("Classifications page", () => {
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

  test("groups the registry by category with colour badge and usage", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/classifications", respond: { status: 200, body: { items: [GDPR, SECRET] } } }]));
    renderPage();

    const regulation = await screen.findByRole("table", { name: "Regulation" });
    expect(within(regulation).getByText("gdpr")).toBeInTheDocument();
    expect(within(regulation).getByText("GDPR")).toBeInTheDocument();
    expect(within(regulation).getByText("Personal data of people in the EU")).toBeInTheDocument();
    expect(within(regulation).getByText("4 assets")).toBeInTheDocument();
    const confidentiality = screen.getByRole("table", { name: "Confidentiality" });
    expect(within(confidentiality).getByText("1 asset")).toBeInTheDocument();
    // An empty category has no table.
    expect(screen.queryByRole("table", { name: "Other" })).not.toBeInTheDocument();
  });

  test("an empty registry and a load failure", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/classifications", respond: { status: 200, body: { items: [] } } }]));
    const { unmount } = renderPage();
    expect(await screen.findByText("No classifications yet")).toBeInTheDocument();
    unmount();
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/classifications", respond: { status: 500, body: {} } }]));
    renderPage();
    expect(await screen.findByText("Failed to load classifications")).toBeInTheDocument();
  });

  test("adding sends the form and a duplicate key is a 409 message", async () => {
    let body: unknown = null;
    let conflict = true;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [GDPR] } } },
        {
          method: "POST",
          match: "/api/v1/classifications",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return conflict ? jsonResponse(409, { status: 409 }) : jsonResponse(201, SECRET);
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "New classification" }));
    const dialog = await screen.findByRole("dialog");
    const submit = within(dialog).getByRole("button", { name: "Create" });
    expect(submit).toBeDisabled();
    await user.type(within(dialog).getByLabelText(/^Key/), "Bad Key");
    expect(within(dialog).getByText(/Use lowercase letters and digits/)).toBeInTheDocument();
    await user.clear(within(dialog).getByLabelText(/^Key/));
    await user.type(within(dialog).getByLabelText(/^Key/), "pci-dss");
    await user.type(within(dialog).getByLabelText(/^Name/), "PCI DSS");
    fireEvent.click(within(dialog).getByLabelText("Category", { selector: "input" }));
    fireEvent.click(await screen.findByRole("option", { name: "Regulation" }));
    await user.click(submit);

    expect(await within(dialog).findByText("Another classification already uses this key.")).toBeInTheDocument();
    expect(body).toEqual({
      key: "pci-dss",
      name: "PCI DSS",
      category: "REGULATION",
      description: null,
      color: "gray",
      position: 1,
    });
    conflict = false;
    await user.click(submit);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("editing puts the row's id", async () => {
    let url = "";
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [GDPR] } } },
        {
          method: "PUT",
          match: "/api/v1/classifications/1",
          respond: (u) => {
            url = u;
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Edit GDPR" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByLabelText(/^Key/)).toHaveValue("gdpr");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(url).toBe("/api/v1/classifications/1"));
  });

  test("deleting a classification in use is refused with an explanation", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [GDPR] } } },
        { method: "DELETE", match: "/api/v1/classifications/1", respond: { status: 409, body: { status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Delete GDPR" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(await within(dialog).findByText(/Assets still carry this classification/)).toBeInTheDocument();
  });

  test.each([
    ["creating", async (user: ReturnType<typeof userEvent.setup>) => {
      await user.click(await screen.findByRole("button", { name: "New classification" }));
      const dialog = await screen.findByRole("dialog");
      await user.type(within(dialog).getByLabelText(/^Key/), "pci-dss");
      await user.type(within(dialog).getByLabelText(/^Name/), "PCI DSS");
      await user.click(within(dialog).getByRole("button", { name: "Create" }));
    }],
    ["editing", async (user: ReturnType<typeof userEvent.setup>) => {
      await user.click(await screen.findByRole("button", { name: "Edit GDPR" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    }],
    ["deleting", async (user: ReturnType<typeof userEvent.setup>) => {
      await user.click(await screen.findByRole("button", { name: "Delete GDPR" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
    }],
  ])("%s a classification refreshes the query vocabulary, which carries the live keys", async (_name, act) => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [GDPR] } } },
        { method: "POST", match: "/api/v1/classifications", respond: { status: 201, body: SECRET } },
        { method: "PUT", match: "/api/v1/classifications/1", respond: new Response(null, { status: 204 }) },
        { method: "DELETE", match: "/api/v1/classifications/1", respond: new Response(null, { status: 204 }) },
      ]),
    );
    const queryClient = clientWithVocabulary();
    const user = userEvent.setup();
    renderPage(queryClient);
    expect(vocabularyStale(queryClient)).toBe(false);
    await act(user);
    await waitFor(() => expect(vocabularyStale(queryClient)).toBe(true));
  });

  test("closing the form returns the focus to the button that opened it, and a new opening starts fresh", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/classifications", respond: { status: 200, body: { items: [GDPR] } } }]));
    const user = userEvent.setup();
    renderPage();
    const add = await screen.findByRole("button", { name: "New classification" });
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
