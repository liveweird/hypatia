import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import SchemaDocumentModal from "./SchemaDocumentModal";
import { syncRunDetail } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { QueryClient } from "@tanstack/react-query";

afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

const DOCUMENT = JSON.stringify({ schemas: [{ name: "public", tables: [] }] });

function paste(text: string) {
  fireEvent.change(screen.getByLabelText("Document"), { target: { value: text } });
}

describe("SchemaDocumentModal", () => {
  test("rejects text that is not a schema document before any request", async () => {
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(<SchemaDocumentModal databaseId={1} opened onClose={() => undefined} onFinished={() => undefined} />);
    expect(screen.getByRole("button", { name: "Import" })).toBeDisabled();
    paste("{ not json");
    expect(screen.getByText(/This is not a schema document/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Import" })).toBeDisabled();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("sends the schemas with the complete and preview switches and reports the run", async () => {
    let body: unknown = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/databases/1/schema-document",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return jsonResponse(200, syncRunDetail({ id: 9, source: "DOCUMENT" }));
          },
        },
      ]),
    );
    const onFinished = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<SchemaDocumentModal databaseId={1} opened onClose={() => undefined} onFinished={onFinished} />);
    paste(DOCUMENT);
    await user.click(screen.getByRole("switch", { name: /The document describes the whole database/ }));
    await user.click(screen.getByRole("button", { name: "Import" }));
    await waitFor(() => expect(onFinished).toHaveBeenCalledWith(9));
    expect(body).toEqual({ preview: false, complete: true, schemas: [{ name: "public", tables: [] }] });
  });

  test("a 400 shows the server's own account of what is wrong", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/databases/1/schema-document",
          respond: {
            status: 400,
            body: { status: 400, detail: "orders.customer_id references the unknown table customers" },
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderWithProviders(<SchemaDocumentModal databaseId={1} opened onClose={() => undefined} onFinished={() => undefined} />);
    paste(DOCUMENT);
    await user.click(screen.getByRole("button", { name: "Import" }));
    expect(await screen.findByText("orders.customer_id references the unknown table customers")).toBeInTheDocument();
  });

  test("a running import elsewhere is a conflict message", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { method: "POST", match: "/api/v1/databases/1/schema-document", respond: { status: 409, body: { status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderWithProviders(<SchemaDocumentModal databaseId={1} opened onClose={() => undefined} onFinished={() => undefined} />);
    paste(DOCUMENT);
    await user.click(screen.getByRole("button", { name: "Import" }));
    expect(await screen.findByText(/An import of this database is running/)).toBeInTheDocument();
  });

  test("a refused document still refreshes the import history, because the server recorded a failed run", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([{ method: "POST", match: "/api/v1/databases/1/schema-document", respond: { status: 400, body: { status: 400, detail: "bad" } } }]),
    );
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["databases", 1, "runs", 1, 10], { items: [], page: 1, pageSize: 10, total: 0 });
    queryClient.setQueryData(["assets", "list"], {});
    const user = userEvent.setup();
    renderWithProviders(<SchemaDocumentModal databaseId={1} opened onClose={() => undefined} onFinished={() => undefined} />, { queryClient });
    paste(DOCUMENT);
    await user.click(screen.getByRole("button", { name: "Import" }));
    await screen.findByText("bad");
    expect(queryClient.getQueryState(["databases", 1, "runs", 1, 10])?.isInvalidated).toBe(true);
    // The catalog itself did not change.
    expect(queryClient.getQueryState(["assets", "list"])?.isInvalidated).toBe(false);
  });
});
