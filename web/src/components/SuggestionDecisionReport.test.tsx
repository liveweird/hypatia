import { describe, expect, test } from "vitest";
import { screen } from "@testing-library/react";
import SuggestionDecisionReport from "./SuggestionDecisionReport";
import type { SuggestionSkipReason } from "../api/suggestions";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestion } from "../test/suggestionFixtures";

// Why a row was left, in the words of its kind. The rest of the report is held by the page's tests.

const left = (rows: Array<[ReturnType<typeof suggestion>, SuggestionSkipReason]>) =>
  renderWithProviders(
    <SuggestionDecisionReport
      report={{ kind: "approve", decided: 0, changed: 0, batches: 1, skipped: rows.map(([row, why]) => ({ row, why })), moreSkipped: 0 }}
      focus={false}
      onDismiss={() => undefined}
    />,
  );

describe("why a suggestion was left as it was", () => {
  test("speaks of references for a reference to Toadie", () => {
    left([
      [referenceSuggestion({ id: 1 }), "LIMIT"],
      [referenceSuggestion({ id: 2 }), "CHANGED_SINCE"],
    ]);
    const [limit, changed] = screen.getAllByRole("listitem");
    expect(limit).toHaveTextContent("Add a Toadie reference (profiler). This asset already has 50 Toadie references of its own, the most one takes.");
    expect(changed).toHaveTextContent("the entity of Toadie that was meant may be gone, another one may have its name, or somebody removed this reference.");
  });

  test("says that a reference whose asset is gone cannot be approved", () => {
    left([[referenceSuggestion({ id: 1 }), "ASSET_REMOVED"]]);
    expect(screen.getByRole("listitem")).toHaveTextContent(
      "What this suggestion is about is no longer in its database, so it cannot be approved. Reject it.",
    );
  });

  test("keeps its words for the other kinds", () => {
    left([
      [suggestion({ id: 1, kind: "CLASSIFICATION", action: "ADD" }), "LIMIT"],
      [suggestion({ id: 2 }), "CHANGED_SINCE"],
    ]);
    const [limit, changed] = screen.getAllByRole("listitem");
    expect(limit).toHaveTextContent("The asset would have more than 50 classifications.");
    expect(changed).toHaveTextContent("What it would replace changed after the agent suggested it.");
  });
});
