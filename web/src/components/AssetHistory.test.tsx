import { afterEach, describe, expect, test, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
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

  test("a decision that a result does not need a classification reads in words, with the source as a link", async () => {
    const params = { classification: "gdpr", other: "shop.public.orders.customer_id", otherId: "12" };
    renderHistory([event({ id: 1, type: "EXEMPTION_ADDED", params }), event({ id: 2, type: "EXEMPTION_REMOVED", params })]);
    expect(await screen.findByText("Checked: does not need gdpr, unlike its source")).toBeInTheDocument();
    expect(screen.getByText("Taken back: that it does not need gdpr")).toBeInTheDocument();
    for (const link of screen.getAllByRole("link", { name: "shop.public.orders.customer_id" })) {
      expect(link).toHaveAttribute("href", "/assets/12");
    }
  });

  test("a Toadie reference reads as how the asset relates to the entity, and which", async () => {
    renderHistory([
      event({ id: 1, type: "REFERENCE_ADDED", params: { kind: "SAME", blueprint: "resource", identifier: "orders-db" } }),
      event({ id: 2, type: "REFERENCE_REMOVED", params: { kind: "USED_BY", blueprint: "service", identifier: "checkout" } }),
    ]);
    expect(await screen.findByText("Toadie reference added: the same as resource / orders-db")).toBeInTheDocument();
    expect(screen.getByText("Toadie reference removed: used by service / checkout")).toBeInTheDocument();
  });

  test("a removed Toadie reference says the note that went with it, hidden characters marked, and nothing where there was none", async () => {
    const params = { kind: "USED_BY", blueprint: "service", identifier: "checkout" };
    renderHistory([
      event({ id: 1, type: "REFERENCE_REMOVED", params: { ...params, note: "Reads it at night.\u200b" } }),
      event({ id: 2, type: "REFERENCE_REMOVED", params }),
    ]);
    const note = (await screen.findByText("Its note:")).parentElement!;
    expect(note).toHaveTextContent("Reads it at night.");
    expect(within(note).getByRole("img", { name: /U\+200B/ })).toBeInTheDocument();
    expect(screen.getAllByText("Its note:")).toHaveLength(1);
  });

  test("a Toadie reference added from a suggestion says whose it was, and that the approver changed it", async () => {
    const params = { kind: "SAME", blueprint: "resource", identifier: "orders-db", suggestedBy: "docs agent", suggestionEdited: "true" };
    renderHistory([event({ id: 1, type: "REFERENCE_ADDED", params })]);
    expect(await screen.findByText("Toadie reference added: the same as resource / orders-db")).toBeInTheDocument();
    expect(screen.getByText("docs agent")).toBeInTheDocument();
    expect(screen.getByText("The approver changed the suggestion before approving it.")).toBeInTheDocument();
  });

  test("an owner reads by its key: set, replaced and cleared", async () => {
    renderHistory([
      event({ id: 1, type: "METADATA_CHANGED", params: { changed: "owner", "owner.to": "payments" } }),
      event({ id: 2, type: "METADATA_CHANGED", params: { changed: "owner", "owner.from": "payments", "owner.to": "retail" } }),
      event({ id: 3, type: "METADATA_CHANGED", params: { changed: "owner", "owner.from": "retail" } }),
    ]);
    expect(await screen.findByText("Owner: payments")).toBeInTheDocument();
    expect(screen.getByText("Owner: payments → retail")).toBeInTheDocument();
    expect(screen.getByText("Owner: cleared")).toBeInTheDocument();
    expect(screen.getAllByText("Metadata changed: Owner")).toHaveLength(3);
  });

  test("an owner kept against Toadie and one removed to follow it each read as one sentence", async () => {
    renderHistory([
      event({ id: 1, type: "OWNER_KEPT", params: { owner: "payments", toadieOwner: "retail" } }),
      event({ id: 2, type: "METADATA_CHANGED", params: { changed: "owner", "owner.from": "billing", followedToadie: "retail" } }),
    ]);
    expect(await screen.findByText("Owner kept: payments, although Toadie says retail")).toBeInTheDocument();
    expect(screen.getByText("Owner billing removed: Toadie decides (retail)")).toBeInTheDocument();
    expect(screen.queryByText("Owner: cleared")).not.toBeInTheDocument();
    expect(screen.queryByText(/^Metadata changed/)).not.toBeInTheDocument();
  });

  test("an entry that applied a suggestion says by which key, and that the approver changed it first", async () => {
    renderHistory([
      event({ id: 1, type: "METADATA_CHANGED", params: { changed: "description", suggestedBy: "profiler" } }),
      event({ id: 2, type: "METADATA_CHANGED", params: { changed: "description", suggestedBy: "docs agent", suggestionEdited: "true" } }),
      event({ id: 3, type: "LINK_ADDED", params: { kind: "DERIVED_FROM", direction: "OUT", suggestedBy: "linker", suggestionEdited: "true" } }),
      event({ id: 4, type: "METADATA_CHANGED", params: { changed: "origin" }, byAgent: true, userName: "trusted-key" }),
    ]);
    const lines = await screen.findAllByText(/^From a suggestion by/);
    expect(lines.map((line) => line.textContent)).toEqual([
      "From a suggestion by profiler",
      "From a suggestion by docs agent",
      "From a suggestion by linker",
    ]);
    // The same words for a text, an origin or the transformation of a link: the entry does not say which was changed.
    expect(screen.getAllByText("The approver changed the suggestion before approving it.")).toHaveLength(2);
    // An entry of a key that applies at once reads as it did, and says nothing of a suggestion.
    expect(screen.getByText(/trusted-key via an agent/)).toBeInTheDocument();
  });

  test("an entry of an approved correction reads as a changed link, with the key it came from", async () => {
    renderHistory([
      event({ id: 1, type: "LINK_CHANGED", params: { kind: "DERIVED_FROM", direction: "OUT", other: "billing.public.orders.total", otherId: "50", suggestedBy: "linker" } }),
    ]);
    expect(await screen.findByText("Link changed (derives from)")).toBeInTheDocument();
    expect(screen.getByText(/^From a suggestion by/)).toHaveTextContent("From a suggestion by linker");
    expect(screen.getByRole("link", { name: "billing.public.orders.total" })).toHaveAttribute("href", "/assets/50");
  });

  test("a changed link says what it said before: the transformation in words, the note whole beneath, hidden characters marked", async () => {
    const long = `First line.\n${"word ".repeat(80)}`;
    renderHistory([
      event({
        id: 1,
        type: "LINK_CHANGED",
        params: {
          kind: "DERIVED_FROM",
          direction: "OUT",
          transformation: "AGGREGATED",
          changed: "transformation,note",
          "transformation.from": "COPY",
          "transformation.to": "AGGREGATED",
          "note.from": long,
          "note.to": "Summed\u202E per order.",
        },
      }),
    ]);
    expect(await screen.findByText("What happens to the data: Copied as is → Aggregated")).toBeInTheDocument();
    expect(screen.getByText("Note")).toBeInTheDocument();
    const before = screen.getByText("Before:").parentElement!;
    expect(before).toHaveTextContent("First line.");
    await userEvent.click(within(before).getByRole("button", { name: /^Show all/ }));
    expect(before.textContent).toContain(long);
    const after = screen.getByText("After:").parentElement!;
    expect(after).toHaveTextContent("Summed per order.");
    expect(within(after).getByRole("img", { name: /U\+202E/ })).toBeInTheDocument();
    expect(after.textContent).not.toContain("\u202E");
  });

  test("a note or a transformation that was cleared still says what it was, and one that was not there says so", async () => {
    renderHistory([
      event({ id: 1, type: "LINK_CHANGED", params: { kind: "DERIVED_FROM", direction: "OUT", changed: "transformation,note", "transformation.from": "COPY", "note.from": "Said before." } }),
      event({ id: 2, type: "LINK_CHANGED", params: { kind: "REFERENCES", direction: "OUT", changed: "note", "note.to": "Said now." } }),
      event({ id: 3, type: "LINK_CHANGED", params: { kind: "DERIVED_FROM", direction: "OUT", changed: "transformation", "transformation.to": "TRANSFORMED", transformation: "TRANSFORMED" } }),
    ]);
    expect(await screen.findByText("What happens to the data: Copied as is → Not stated")).toBeInTheDocument();
    expect(screen.getByText("What happens to the data: Not stated → Transformed")).toBeInTheDocument();
    const before = screen.getAllByText("Before:").map((label) => label.parentElement!.textContent);
    const after = screen.getAllByText("After:").map((label) => label.parentElement!.textContent);
    expect(before).toEqual(["Before:Said before.", "Before:no note"]);
    expect(after).toEqual(["After:no note", "After:Said now."]);
  });

  test("a removed link says the note that went with it, whole, hidden characters marked, and nothing where there was none", async () => {
    const params = { kind: "DERIVED_FROM", direction: "OUT" };
    renderHistory([
      event({ id: 1, type: "LINK_REMOVED", params: { ...params, note: "Loaded at night.\nBy hand\u200b." } }),
      event({ id: 2, type: "LINK_REMOVED", params }),
    ]);
    const note = (await screen.findByText("Its note:")).parentElement!;
    expect(note).toHaveTextContent("Loaded at night. By hand");
    expect(within(note).getByRole("img", { name: /U\+200B/ })).toBeInTheDocument();
    expect(note.textContent).not.toContain("\u200B");
    expect(screen.queryByText(/no note|Before:|After:/)).not.toBeInTheDocument();
  });

  test("an entry of a changed link from before the history said what changed reads as it did", async () => {
    renderHistory([event({ id: 1, type: "LINK_CHANGED", params: { kind: "DERIVED_FROM", direction: "OUT", transformation: "COPY" } })]);
    expect(await screen.findByText("Link changed (derives from)")).toBeInTheDocument();
    expect(screen.queryByText(/What happens to the data|Note|Before:|After:/)).not.toBeInTheDocument();
  });

  test("the keys of a suggestion are shown as they are: a hiding character gets its mark, a comma in a name stays", async () => {
    renderHistory([event({ id: 1, type: "METADATA_CHANGED", params: { changed: "description", suggestedBy: "a, b\u202Ec" } })]);
    const line = await screen.findByText(/From a suggestion by/);
    expect(line).toHaveTextContent("a, b");
    expect(line.querySelector("bdi")).not.toBeNull();
    expect(line.textContent).not.toContain("\u202E");
  });

  test("an empty history says so", async () => {
    renderHistory([]);
    expect(await screen.findByText("Nothing recorded yet.")).toBeInTheDocument();
  });
});
