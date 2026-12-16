import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import AssetChildren from "./AssetChildren";
import { asset, page } from "../test/assetFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

afterEach(() => vi.unstubAllGlobals());

const schema = asset({ id: 5, kind: "SCHEMA", name: "public", parentId: 100, childCount: 3, tableType: null, rowEstimate: null });

describe("AssetChildren", () => {
  test("a database lists its schemas, a removed one reading as removed", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([{ match: "/api/v1/assets", respond: { status: 200, body: page([schema, { ...schema, id: 6, name: "old", state: "REMOVED" as const }]) } }]),
    );
    renderWithProviders(<AssetChildren asset={asset({ id: 100, kind: "DATABASE", name: "billing" })} />);
    expect(await screen.findByRole("link", { name: "public" })).toBeInTheDocument();
    expect(screen.getByRole("list", { name: "Schemas" })).toBeInTheDocument();
    expect(screen.getByText("Gone from the database")).toBeInTheDocument();
    expect(screen.getAllByText("3 tables")).toHaveLength(2);
  });

  test("a database without schemas says so", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/assets", respond: { status: 200, body: page([]) } }]));
    renderWithProviders(<AssetChildren asset={asset({ id: 100, kind: "DATABASE", name: "billing" })} />);
    expect(await screen.findByText("Nothing here yet.")).toBeInTheDocument();
  });

  test("a schema pages its tables and a failure is shown", async () => {
    const calls: string[] = [];
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/assets",
          respond: (url) => {
            calls.push(url);
            return new URL(url, "http://x").searchParams.get("page") === "2"
              ? jsonResponse(500, { title: "Boom", status: 500 })
              : jsonResponse(200, { items: [asset({ id: 31, name: "t1" })], page: 1, pageSize: 60, total: 90 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderWithProviders(<AssetChildren asset={schema} />);
    expect(await screen.findByRole("link", { name: "t1" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    await waitFor(() => expect(calls.some((url) => url.includes("page=2"))).toBe(true));
  });

  test("an asset that has no children renders nothing", () => {
    vi.stubGlobal("fetch", mockFetch([]));
    const { container } = renderWithProviders(<AssetChildren asset={asset({ id: 20, kind: "COLUMN" })} />);
    expect(container.querySelector(".mantine-Paper-root")).toBeNull();
  });
});
