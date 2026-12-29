import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen } from "@testing-library/react";
import SuggestionChange from "./SuggestionChange";
import i18n from "../i18n";
import type { Suggestion } from "../api/suggestions";
import { ref } from "../test/assetFixtures";
import { renderWithProviders } from "../test/render";
import { suggestion } from "../test/suggestionFixtures";

const LONG = `${"Summed over the lines of the order. ".repeat(12)}The end.`;

/** A waiting correction of a derived link: now "copied, Old note", suggested "aggregated, New note". */
function correction(overrides: Partial<Suggestion> = {}): Suggestion {
  return suggestion({
    kind: "LINK",
    action: "CHANGE",
    linkKind: "DERIVED_FROM",
    linkId: 3,
    target: ref({ id: 50, kind: "COLUMN", name: "total", path: "billing.public.orders.total" }),
    text: "New note",
    transformation: "AGGREGATED",
    current: { text: "Old note", origin: null, owner: null, transformation: "COPY", toadieOwner: null },
    ...overrides,
  });
}

const is = (text: string | null, transformation: Suggestion["transformation"]) => ({ text, origin: null, owner: null, transformation, toadieOwner: null });

/** The lines of the change as they read, a label and its value together. */
const show = (row: Suggestion) =>
  renderWithProviders(<SuggestionChange suggestion={row} />).container.textContent ?? "";

describe("a correction of a link", () => {
  afterEach(() => act(() => i18n.changeLanguage("en")));

  test("shows the ends, and what differs from one value to the other", () => {
    const seen = show(correction());
    expect(seen).toContain("Correct a link");
    expect(screen.getByText("Derives from")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /orders\. total$/ })).toHaveAttribute("href", "/assets/50");
    expect(screen.getByText("What happens to the data: from Copied as is to Aggregated")).toBeInTheDocument();
    expect(seen).toContain("Note:New noteNow:Old note");
    // the suggested transformation is never a badge beside the ends, where it would read as what the link says
    expect(screen.queryByText("Aggregated", { exact: true })).not.toBeInTheDocument();
  });

  test("leaves out what stays as it is", () => {
    const seen = show(correction({ text: "Old note" }));
    expect(screen.getByText(/from Copied as is to Aggregated/)).toBeInTheDocument();
    expect(seen).not.toContain("Note:");
    expect(seen).not.toContain("Now:");
  });

  test("leaves out the transformation that stays", () => {
    const seen = show(correction({ transformation: "COPY" }));
    expect(seen).not.toContain("What happens to the data");
    expect(seen).toContain("Note:New noteNow:Old note");
  });

  test("says a cleared note and a cleared transformation in words", () => {
    const seen = show(correction({ text: null, transformation: null }));
    expect(screen.getByText("What happens to the data: from Copied as is to Not stated")).toBeInTheDocument();
    expect(seen).toContain("Note:no noteNow:Old note");
  });

  test("says in words that there was no note and no transformation", () => {
    const seen = show(correction({ current: is(null, null) }));
    expect(screen.getByText("What happens to the data: from Not stated to Aggregated")).toBeInTheDocument();
    expect(seen).toContain("Note:New noteNow:no note");
  });

  test("that the link already says tells so", () => {
    const seen = show(correction({ current: is("New note", "AGGREGATED"), condition: "ALREADY_SO" }));
    expect(screen.getByText("The link already says this.")).toBeInTheDocument();
    expect(seen).not.toContain("Note:");
  });

  test("of a link that is not derived has no word about the data", () => {
    const seen = show(correction({ linkKind: "REFERENCES", transformation: null, current: is("Old note", null) }));
    expect(seen).not.toContain("What happens to the data");
    expect(seen).toContain("Note:New noteNow:Old note");
  });

  test("a long note is cut, with the same button as any other text", async () => {
    show(correction({ text: LONG }));
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: /^Show all \(\d+ more characters\)$/ }));
    expect(screen.getByRole("button", { name: "Show less" })).toHaveAttribute("aria-expanded", "true");
  });

  test("of a long note that would be deleted, its disclosure is the row's", async () => {
    const onOpenChange = vi.fn();
    renderWithProviders(
      <SuggestionChange suggestion={correction({ text: null, current: is(LONG, "COPY") })} disclosure={{ open: false, onOpenChange }} />,
    );
    await userEvent.setup().click(screen.getByRole("button", { name: /^Show all/ }));
    expect(onOpenChange).toHaveBeenCalledWith(true);
  });

  test("the replaced note opens with the row too, also beside a short new one", async () => {
    const onOpenChange = vi.fn();
    const row = correction({ current: is(LONG, "COPY") });
    const { rerender } = renderWithProviders(<SuggestionChange suggestion={row} disclosure={{ open: false, onOpenChange }} />);
    await userEvent.setup().click(screen.getByRole("button", { name: /^Show all/ }));
    expect(onOpenChange).toHaveBeenCalledWith(true);
    rerender(<SuggestionChange suggestion={row} disclosure={{ open: true, onOpenChange }} />);
    expect(screen.getByRole("button", { name: "Show less" })).toBeInTheDocument();
  });

  // The link is gone: `current` is empty, and that is not "it had no note".
  test.each<[string, Partial<Suggestion>]>([
    ["a removed link", { condition: "LINK_GONE", current: is(null, null) }],
    ["a removed link under a removed end", { condition: "ASSET_REMOVED", current: is(null, null) }],
  ])("of %s shows what is suggested and nothing as before", (_name, overrides) => {
    const seen = show(correction(overrides));
    expect(seen).toContain("What happens to the data:Aggregated");
    expect(seen).toContain("Note:New note");
    expect(seen).not.toContain("Now:");
    expect(seen).not.toMatch(/from Not stated/);
  });

  test("under a removed end whose link is still there, shows what it says now", () => {
    expect(show(correction({ condition: "ASSET_REMOVED" }))).toContain("Note:New noteNow:Old note");
  });

  // Decided: the link says what it became. As with a text, the suggested value and, where it is something else, what is there now.
  test.each<Suggestion["status"]>(["APPROVED", "REJECTED", "OBSOLETE"])("that is %s claims no value before", (status) => {
    const seen = show(correction({ status, condition: null, current: is("New note", "AGGREGATED") }));
    expect(seen).toContain("What happens to the data:Aggregated");
    expect(seen).toContain("Note:New note");
    expect(seen).not.toContain("Now:");
    expect(seen).not.toContain("already says");
    expect(seen).not.toMatch(/\bfrom Copied/);
  });

  test("that was rejected shows what is there now where it differs", () => {
    const seen = show(correction({ status: "REJECTED", condition: null }));
    expect(seen).toContain("What happens to the data:AggregatedNow:Copied as is");
    expect(seen).toContain("Note:New noteNow:Old note");
    expect(seen).not.toMatch(/from Copied/);
  });

  test("that was decided says nothing is there now when nothing can be read", () => {
    const seen = show(correction({ status: "APPROVED", condition: null, current: is(null, null) }));
    expect(seen).not.toContain("Now:");
  });

  test("reads in Polish", async () => {
    await act(() => i18n.changeLanguage("pl"));
    const seen = show(correction({ text: null, transformation: null }));
    expect(seen).toContain("Popraw powiązanie");
    expect(screen.getByText("Co dzieje się z danymi: Kopia bez zmian → Nie podano")).toBeInTheDocument();
    expect(seen).toContain("Notatka:brak notatkiTeraz:Old note");
  });
});
