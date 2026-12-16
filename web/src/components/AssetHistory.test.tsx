import { afterEach, describe, expect, test, vi } from "vitest";
import { screen } from "@testing-library/react";
import AssetHistory from "./AssetHistory";
import { event, page } from "../test/assetFixtures";
import { mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

afterEach(() => vi.unstubAllGlobals());

function renderHistory(events: ReturnType<typeof event>[]) {
  vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/assets/10/events", respond: { status: 200, body: page(events) } }]));
  return renderWithProviders(<AssetHistory assetId={10} />);
}

describe("AssetHistory lines", () => {
  test("a change reads from-to, set, cleared, added and removed, with enum names and booleans in words", async () => {
    renderHistory([
      event({
        id: 1,
        type: "STRUCTURE_CHANGED",
        params: {
          changed: "tableType,nullable,generated,comment,defaultExpression,keys,unknownField",
          "tableType.from": "TABLE",
          "tableType.to": "VIEW",
          "nullable.from": "true",
          "nullable.to": "false",
          "generated.to": "true",
          "comment.from": "old",
          "defaultExpression.added": "now()",
          "defaultExpression.removed": "0",
          "keys.removed": "orders_uq",
        },
      }),
      event({ id: 2, type: "RESTORED" }),
      event({ id: 3, type: "LINK_CHANGED", params: { kind: "DERIVED_FROM", direction: "IN" } }),
      event({ id: 4, type: "LINK_REMOVED", params: { kind: "DUPLICATES", direction: "OUT" } }),
      event({ id: 5, type: "LINK_ADDED", params: { kind: "OTHER" }, userDeleted: true, userName: "Gone Person" }),
      event({ id: 6, type: "METADATA_CHANGED", params: { changed: "origin,tableType", "origin.from": "FILE_IMPORT", "origin.to": "SOMETHING_NEW", "tableType.to": "ALIEN" } }),
      event({ id: 7, type: "SOMETHING_ELSE" as never }),
    ]);
    expect(await screen.findByText("Structure changed: Type, Nullable, Generated, Comment in the database, Default, Keys, unknownField")).toBeInTheDocument();
    expect(screen.getByText("Type: Table → View")).toBeInTheDocument();
    expect(screen.getByText("Nullable: Yes → No")).toBeInTheDocument();
    expect(screen.getByText("Generated: Yes")).toBeInTheDocument();
    expect(screen.getByText("Comment in the database: cleared")).toBeInTheDocument();
    expect(screen.getByText("Default: added now(), removed 0")).toBeInTheDocument();
    expect(screen.getByText("Keys: removed orders_uq")).toBeInTheDocument();
    expect(screen.getByText("Back in the database")).toBeInTheDocument();
    expect(screen.getByText(/^Link changed \(.+\)$/)).toBeInTheDocument();
    expect(screen.getByText(/^Link removed \(.+\)$/)).toBeInTheDocument();
    expect(screen.getByText("Link added ()")).toBeInTheDocument();
    expect(screen.getByText(/Gone Person \(account removed\)/)).toBeInTheDocument();
    expect(screen.getByText("Data origin: File import → SOMETHING_NEW")).toBeInTheDocument();
    expect(screen.getByText("Type: ALIEN")).toBeInTheDocument();
    expect(screen.getByText("SOMETHING_ELSE")).toBeInTheDocument();
  });

  test("an empty history says so", async () => {
    renderHistory([]);
    expect(await screen.findByText("Nothing recorded yet.")).toBeInTheDocument();
  });
});
