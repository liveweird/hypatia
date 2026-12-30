import { afterEach, describe, expect, test, vi } from "vitest";
import { useState } from "react";
import userEvent from "@testing-library/user-event";
import { screen } from "@testing-library/react";
import SuggestionChange from "./SuggestionChange";
import type { Suggestion } from "../api/suggestions";
import i18n from "../i18n";
import { ownerRef } from "../test/assetFixtures";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";

// The line of a suggested reference to Toadie, and of a link to remove. The other kinds are read through the page's and the card's tests.

afterEach(async () => {
  await i18n.changeLanguage("en");
});

const LONG = `${"Its README names this service. ".repeat(14)}The end.`;
const payments = ownerRef({ name: "Payments" });
const data = ownerRef({ id: 4, key: "data", name: "Data platform" });
const current = (text: string | null, owner: Suggestion["current"]["owner"] = null) => ({ text, origin: null, owner, transformation: null, toadieOwner: null });

const GIVEN = /^If approved, Toadie gives this asset the owner /;
const OWNER_WORDS = /owner/i;

/** A row about a SAME reference whose approval would change the owner Toadie gives from `now` to `then`. */
function effecting(
  action: "ADD" | "REMOVE",
  now: Suggestion["current"]["owner"],
  then: Suggestion["current"]["owner"],
  hand: Suggestion["current"]["owner"] = null,
) {
  const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: now, toadieOwnerThen: then } });
  return referenceSuggestion({ action, reference, current: current(null, hand) });
}

describe("a suggested reference to Toadie", () => {
  test("says what the entity was called when it was suggested, where Toadie renamed it since", () => {
    const reference = suggestedReference({ identifier: "payments", suggestedAs: { blueprint: "service", identifier: "check\u202Eout" } });
    renderWithProviders(<SuggestionChange suggestion={referenceSuggestion({ reference })} />);
    expect(screen.getByText("service / payments")).toBeInTheDocument();
    expect(screen.getByText(/^When suggested:/)).toHaveTextContent("service / check");
    expect(screen.getByText(/^When suggested:/).textContent).not.toContain("\u202E");
  });

  test.each([
    ["it goes by the names that were suggested", null],
    ["only the case of a letter differs", { blueprint: "Service", identifier: "CHECKOUT" }],
  ])("says nothing of it where %s", (_case, suggestedAs) => {
    renderWithProviders(<SuggestionChange suggestion={referenceSuggestion({ reference: suggestedReference({ suggestedAs }) })} />);
    expect(screen.queryByText(/When suggested/)).not.toBeInTheDocument();
  });

  test("says the action, the relation, the entity by its title and names, and the agent's note", () => {
    const reference = suggestedReference({ kind: "USED_BY", title: "Checkout service" });
    renderWithProviders(<SuggestionChange suggestion={referenceSuggestion({ reference, text: "Found in its README" })} />);

    expect(screen.getByText("Add a Toadie reference")).toBeInTheDocument();
    expect(screen.getByText("Used by")).toBeInTheDocument();
    expect(screen.getByText("Checkout service")).toBeInTheDocument();
    expect(screen.getByText("service / checkout")).toBeInTheDocument();
    expect(screen.getByText("Note:")).toBeInTheDocument();
    expect(screen.getByText("Found in its README")).toBeInTheDocument();
    // an entity that is there is not remarked on
    expect(screen.queryByText(/Toadie since|Not found|Not checked/)).not.toBeInTheDocument();
    expect(screen.queryByText(OWNER_WORDS)).not.toBeInTheDocument();
  });

  test("without a title the two names stand once", () => {
    renderWithProviders(<SuggestionChange suggestion={referenceSuggestion()} />);
    expect(screen.getByText("Same as")).toBeInTheDocument();
    expect(screen.getAllByText("service / checkout")).toHaveLength(1);
  });

  test("a hidden character in a title or a note is marked, not obeyed", () => {
    const reference = suggestedReference({ title: "Order\u202Eintake" });
    renderWithProviders(<SuggestionChange suggestion={referenceSuggestion({ reference, text: "a\u200Bb" })} />);
    expect(screen.getAllByRole("img", { name: /U\+202E/ })).toHaveLength(1);
    expect(screen.getAllByRole("img", { name: /U\+200B/ })).toHaveLength(1);
  });

  test.each([
    ["GONE", "No longer in Toadie"],
    ["UNKNOWN", "Not found in Toadie"],
    ["NOT_READ", "Not checked in Toadie"],
  ] as const)("says that the entity is %s", (toadieState, words) => {
    renderWithProviders(<SuggestionChange suggestion={referenceSuggestion({ reference: suggestedReference({ toadieState }) })} />);
    expect(screen.getByText(words)).toBeInTheDocument();
    // the card's explanation of an unknown name would leave out that the entity may have been removed
    expect(screen.queryByText(/mistyped/)).not.toBeInTheDocument();
  });

  test("a long note is cut, and the caller says whether it is open", async () => {
    function Controlled() {
      const [open, setOpen] = useState(false);
      return (
        <>
          <SuggestionChange suggestion={referenceSuggestion({ text: LONG })} disclosure={{ open, onOpenChange: setOpen }} />
          <output>{open ? "read" : "unread"}</output>
        </>
      );
    }
    renderWithProviders(<Controlled />);
    expect(screen.queryByText(LONG)).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: /^Show all/ }));
    expect(screen.getByText(LONG)).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("read");
  });

  test("a removal says the note of the reference it would delete, as that note's and not as the agent's", () => {
    const reference = suggestedReference({ referenceId: 9 });
    renderWithProviders(
      <SuggestionChange suggestion={referenceSuggestion({ action: "REMOVE", reference, current: current("Entered by a person") })} />,
    );
    expect(screen.getByText("Remove a Toadie reference")).toBeInTheDocument();
    expect(screen.getByText("Note on the reference:")).toBeInTheDocument();
    expect(screen.getByText("Entered by a person")).toBeInTheDocument();
    expect(screen.queryByText("Note:")).not.toBeInTheDocument();
  });

  test("the note a removal would delete is cut and opened by the caller, as the agent's is", async () => {
    const onOpenChange = vi.fn();
    const row = referenceSuggestion({ action: "REMOVE", reference: suggestedReference({ referenceId: 9 }), current: current(LONG) });
    renderWithProviders(<SuggestionChange suggestion={row} disclosure={{ open: false, onOpenChange }} />);
    expect(screen.queryByText(LONG)).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: /^Show all/ }));
    expect(onOpenChange).toHaveBeenCalledWith(true);
  });

  describe("what an approval would do to the owner", () => {
    const unread = referenceSuggestion({ reference: suggestedReference({ toadieState: "NOT_READ" }) });

    test("may give one once Toadie is read", () => {
      renderWithProviders(<SuggestionChange suggestion={unread} />);
      expect(screen.getByText(OWNER_WORDS)).toHaveTextContent("An owner from Toadie can follow for this asset once Toadie is read.");
    });

    test("may give one once Toadie is read, in Polish", async () => {
      await i18n.changeLanguage("pl");
      renderWithProviders(<SuggestionChange suggestion={unread} />);
      expect(screen.getByText("Po odczytaniu Toadie ten zasób może dostać z niego właściciela.")).toBeInTheDocument();
    });

    test("gives one", () => {
      renderWithProviders(<SuggestionChange suggestion={effecting("ADD", null, payments)} />);
      expect(
        screen.getByText(
          "If approved, Toadie gives this asset the owner Payments. That also counts for everything below it that has no nearer owner.",
        ),
      ).toBeInTheDocument();
    });

    test("gives one by taking a second team away", () => {
      renderWithProviders(<SuggestionChange suggestion={effecting("REMOVE", null, data)} />);
      expect(screen.getByText(GIVEN)).toHaveTextContent("the owner Data platform.");
    });

    test("takes one away with the reference it came from", () => {
      renderWithProviders(<SuggestionChange suggestion={effecting("REMOVE", payments, null)} />);
      expect(
        screen.getByText(
          "If approved, this asset no longer gets the owner Payments from this reference. It then has the owner of what contains it, if there is one.",
        ),
      ).toBeInTheDocument();
    });

    test("takes one away by naming a second team", () => {
      renderWithProviders(<SuggestionChange suggestion={effecting("ADD", payments, null)} />);
      expect(
        screen.getByText(
          "If approved, this asset's references point to more than one team in Toadie, so the owner Payments no longer counts. " +
            "It then has the owner of what contains it, if there is one.",
        ),
      ).toBeInTheDocument();
    });

    test.each([
      ["given", "ADD", null, payments],
      ["taken by a removal", "REMOVE", payments, null],
      ["taken by an addition", "ADD", payments, null],
    ] as const)("says only that the owner set by hand stays, where one would be %s", (_case, action, now, then) => {
      renderWithProviders(<SuggestionChange suggestion={effecting(action, now, then, data)} />);
      expect(screen.getByText(OWNER_WORDS)).toHaveTextContent(
        "This asset has its own owner, Data platform, who stays. Where Toadie's differs, the asset is listed under Owners to decide.",
      );
      expect(screen.queryByText(/^If approved/)).not.toBeInTheDocument();
    });

    test("says it in Polish too", async () => {
      await i18n.changeLanguage("pl");
      renderWithProviders(<SuggestionChange suggestion={effecting("ADD", null, payments)} />);
      expect(screen.getByText("Dodaj odniesienie do Toadie")).toBeInTheDocument();
      expect(screen.getByText(/^Po zatwierdzeniu ten zasób dostanie z Toadie właściciela Payments\./)).toBeInTheDocument();
    });

    test("says in Polish what approving an addition would take away", async () => {
      await i18n.changeLanguage("pl");
      renderWithProviders(<SuggestionChange suggestion={effecting("ADD", payments, null)} />);
      expect(
        screen.getByText(/^Jeśli to zatwierdzisz, odniesienia tego zasobu wskażą w Toadie więcej niż jeden zespół, więc właściciel Payments/),
      ).toBeInTheDocument();
    });
  });
});

describe("a link to remove", () => {
  const removal = (overrides: Partial<Suggestion> = {}) =>
    suggestion({ kind: "LINK", action: "REMOVE", linkKind: "DERIVED_FROM", linkId: 5, text: null, current: current("Entered by a person"), ...overrides });

  test("says the note that would go with it, as the link's and not as the agent's", () => {
    renderWithProviders(<SuggestionChange suggestion={removal()} />);
    expect(screen.getByText("Note on the link:").parentElement).toHaveTextContent("Entered by a person");
    expect(screen.queryByText("Note:")).not.toBeInTheDocument();
  });

  test("has its note cut and opened by the caller, so that a cut one counts as unread", async () => {
    const onOpenChange = vi.fn();
    renderWithProviders(<SuggestionChange suggestion={removal({ current: current(LONG) })} disclosure={{ open: false, onOpenChange }} />);
    expect(screen.queryByText(LONG)).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: /^Show all/ }));
    expect(onOpenChange).toHaveBeenCalledWith(true);
  });

  test.each([
    ["without a note", removal({ current: current(null) })],
    ["already gone", removal({ condition: "ALREADY_SO", current: current(null) })],
    ["decided", removal({ status: "REJECTED", condition: null })],
  ])("says nothing of a note when it is %s", (_, row) => {
    renderWithProviders(<SuggestionChange suggestion={row} />);
    expect(screen.queryByText("Note on the link:")).not.toBeInTheDocument();
  });
});
