import { afterEach, describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import SuggestionBulkBar from "./SuggestionBulkBar";
import type { Suggestion } from "../api/suggestions";
import i18n from "../i18n";
import { ownerRef, ref } from "../test/assetFixtures";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";

// What the bar says about owners. The rest of the bar is held by the page's tests (SuggestionsDecisions.test.tsx).

afterEach(async () => {
  await i18n.changeLanguage("en");
});

const nothing = () => undefined;

function bar(rows: Suggestion[], pageIds: ReadonlySet<number> | null = null) {
  renderWithProviders(
    <SuggestionBulkBar
      rows={rows}
      pageIds={pageIds}
      wasOpened={() => false}
      full={false}
      busy={false}
      onApprove={nothing}
      onReject={nothing}
      onClear={nothing}
      onUnselect={nothing}
      onOpen={nothing}
    />,
  );
}

const table = (id: number, name: string) => ref({ id, kind: "TABLE", name, path: `billing.public.${name}`, tableId: null });
const payments = ownerRef({ name: "Payments" });
const data = ownerRef({ id: 4, key: "data", name: "Data platform" });

/** An addition that would give its asset the owner `then`, unless `hand` set one. */
function giving(id: number, name: string, then = payments, hand: Suggestion["current"]["owner"] = null) {
  const reference = suggestedReference({ identifier: name, ownerEffect: { toadieOwnerNow: null, toadieOwnerThen: then } });
  return referenceSuggestion({ id, asset: table(id, name), reference, current: { text: null, origin: null, owner: hand, transformation: null, toadieOwner: null } });
}

const WARNING = /can change who owns an asset and what is below it/;

/** A removal that alone changes no owner, of the reference `name` on the schema `public` of the database `database`. */
function removing(id: number, database: string, name: string) {
  const asset = ref({ id: database.length, kind: "SCHEMA", name: "public", path: `${database}.public`, tableId: null });
  return referenceSuggestion({ id, action: "REMOVE", asset, reference: suggestedReference({ identifier: name, referenceId: id }) });
}

/** A suggestion to set the owner of the table `name` to Data platform, where Toadie names Payments. */
function setting(id: number, name: string) {
  const current = { text: null, origin: null, owner: null, transformation: null, toadieOwner: payments };
  return suggestion({ id, kind: "OWNER", action: "SET", text: null, owner: data, asset: table(id, name), table: null, current });
}

describe("the owners that a bulk approval can change", () => {
  test("counts the rows that would change one, not those with an owner set by hand or with no effect", () => {
    bar([giving(1, "orders"), giving(2, "invoices", data), giving(3, "carts", payments, data), referenceSuggestion({ id: 4 }), suggestion({ id: 5 })]);
    expect(screen.getByText("2 of them can change who owns an asset and what is below it.")).toBeInTheDocument();
  });

  test("leaves out a row that a bulk approval skips", () => {
    bar([giving(1, "orders"), { ...giving(2, "invoices", data), condition: "RIVAL" }]);
    expect(screen.getByText("1 of them can change who owns an asset and what is below it.")).toBeInTheDocument();
  });

  test("says nothing when no selected row can", () => {
    bar([giving(3, "carts", payments, data), referenceSuggestion({ id: 4 }), suggestion({ id: 5 })]);
    expect(screen.queryByText(WARNING)).not.toBeInTheDocument();
    expect(screen.queryByRole("group", { name: "What the decision would leave out" })).not.toBeInTheDocument();
  });

  test("shows which they are, each with what it alone would do, also those on another page", async () => {
    bar([giving(1, "orders"), giving(2, "invoices", data)], new Set([1]));
    const user = userEvent.setup();
    expect(screen.queryByRole("list")).not.toBeInTheDocument();
    const show = screen.getByRole("button", { name: "Show them" });
    expect(show).toHaveAttribute("aria-expanded", "false");

    await user.click(show);

    const items = within(screen.getByRole("list")).getAllByRole("listitem");
    expect(items).toHaveLength(2);
    expect(items[0]).toHaveTextContent(
      "billing.public.orders: Add a Toadie reference (service / orders). If approved, Toadie gives this asset the owner Payments.",
    );
    expect(items[1]).toHaveTextContent("billing.public.invoices: Add a Toadie reference (service / invoices).");
    expect(items[1]).toHaveTextContent("the owner Data platform.");
    const close = screen.getByRole("button", { name: "Show less" });
    expect(close).toHaveAttribute("aria-expanded", "true");
    await user.click(close);
    expect(screen.queryByRole("list")).not.toBeInTheDocument();
  });

  test("warns where no row alone changes an owner and several are about one asset, naming it by its whole path", async () => {
    bar([removing(1, "billing", "a"), removing(2, "billing", "b"), removing(3, "crm", "c")]);
    expect(
      screen.getByText(
        "1 asset has more than one “Same as” suggestion among these: what they do to its owner together is not worked out here.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(WARNING)).not.toBeInTheDocument();

    await userEvent.setup().click(screen.getByRole("button", { name: "Show them" }));

    expect(screen.getByRole("listitem")).toHaveTextContent(
      "billing.public: 2 of these are about this asset. What they do to its owner together is not worked out here. " +
        "Approve them one at a time to see it.",
    );
    expect(screen.queryByText("What each would do on its own:")).not.toBeInTheDocument();
  });

  test("says what each would do on its own apart from what they do together", async () => {
    const twice = { ...giving(2, "orders", data), asset: table(1, "orders") };
    bar([giving(1, "orders"), twice, removing(3, "crm", "a"), removing(4, "crm", "b")]);
    expect(screen.getByText("2 of them can change who owns an asset and what is below it.")).toBeInTheDocument();
    expect(
      screen.getByText(
        "2 assets have more than one “Same as” suggestion each among these: what those do to an owner together is not worked out here.",
      ),
    ).toBeInTheDocument();

    await userEvent.setup().click(screen.getByRole("button", { name: "Show them" }));

    const [together, alone] = screen.getAllByRole("list");
    expect(together).toHaveTextContent("billing.public.orders: 2 of these are about this asset.");
    expect(together).toHaveTextContent("crm.public: 2 of these are about this asset.");
    expect(screen.getByText("What each would do on its own:")).toBeInTheDocument();
    expect(within(alone).getAllByRole("listitem")).toHaveLength(2);
  });

  test("is a note beside what the decision would leave out, not one of it, and its list scrolls by keyboard", async () => {
    bar([giving(1, "orders"), { ...giving(2, "invoices"), condition: "RIVAL" }]);
    const note = screen.getByRole("note");
    expect(note).toHaveTextContent("1 of them can change who owns an asset");
    expect(screen.getByRole("group", { name: "What the decision would leave out" })).not.toContainElement(note);
    // the only alert is the one about the skipped row
    expect(screen.getByRole("alert")).toHaveTextContent("needs a closer look");

    await userEvent.setup().click(screen.getByRole("button", { name: "Show it" }));

    const list = screen.getByRole("group", { name: "What they can do to owners" });
    expect(list).toHaveAttribute("tabindex", "0");
    expect(list.style.overflowY).toBe("auto");
    expect(list.style.maxHeight).not.toBe("");
    expect(screen.getByRole("button", { name: "Show less" })).toHaveAttribute("aria-controls", list.id);
  });

  test("speaks Polish about what several do together", async () => {
    await i18n.changeLanguage("pl");
    bar([removing(1, "billing", "a"), removing(2, "billing", "b")]);
    expect(
      screen.getByText(
        "1 zasób ma wśród nich więcej niż jedną propozycję „To samo co”: co razem zrobią z jego właścicielem, nie jest tu wyliczone.",
      ),
    ).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Pokaż je" }));
    expect(screen.getByRole("listitem")).toHaveTextContent(
      "billing.public: 2 z nich dotyczą tego zasobu. Co razem zrobią z jego właścicielem, nie jest tu wyliczone. " +
        "Zatwierdzaj je pojedynczo, aby to zobaczyć.",
    );
  });

  test("speaks Polish with the plural of the count", async () => {
    await i18n.changeLanguage("pl");
    bar([giving(1, "orders")]);
    expect(screen.getByText("1 z nich może zmienić właściciela zasobu i tego, co poniżej.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Pokaż ją" })).toBeInTheDocument();
  });

  test("says how many set an owner other than Toadie's, beside the other numbers and not added to them", async () => {
    bar([giving(1, "orders"), setting(2, "invoices"), removing(3, "billing", "a"), removing(4, "billing", "b")]);
    const note = screen.getByRole("note");
    expect(note).toHaveTextContent("1 of them can change who owns an asset");
    expect(note).toHaveTextContent("1 asset has more than one “Same as” suggestion");
    expect(
      screen.getByText("1 of them sets an owner other than the one Toadie names, so its asset then waits under Owners to decide."),
    ).toBeInTheDocument();

    await userEvent.setup().click(screen.getByRole("button", { name: "Show them" }));

    const listed = screen.getAllByRole("listitem").map((item) => item.textContent);
    expect(listed).toContain(
      "billing.public.invoices: Set the owner. Toadie names Payments for this asset, so once this is approved the asset waits " +
        "under Owners to decide until somebody chooses. Until then the approved owner counts.",
    );
    expect(listed).toHaveLength(3);
  });

  test("says it where nothing else can change an owner", () => {
    bar([setting(1, "orders"), setting(2, "invoices")]);
    expect(
      screen.getByText("2 of them set an owner other than the one Toadie names, so their assets then wait under Owners to decide."),
    ).toBeInTheDocument();
    expect(screen.queryByText(WARNING)).not.toBeInTheDocument();
  });

  test("speaks Polish about an owner other than Toadie's", async () => {
    await i18n.changeLanguage("pl");
    bar([setting(1, "orders"), setting(2, "invoices")]);
    expect(
      screen.getByText(
        "2 z nich ustawiają właściciela innego, niż wskazuje Toadie, więc te zasoby trafią potem na listę Właściciele do rozstrzygnięcia.",
      ),
    ).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Pokaż je" }));
    expect(screen.getAllByRole("listitem")[0]).toHaveTextContent(
      "Toadie wskazuje dla tego zasobu właściciela Payments, więc po zatwierdzeniu zasób trafi na listę " +
        "Właściciele do rozstrzygnięcia i poczeka tam, aż ktoś rozstrzygnie. Do tego czasu liczy się zatwierdzony właściciel.",
    );
  });

  test("speaks Polish about two rows", async () => {
    await i18n.changeLanguage("pl");
    bar([giving(1, "orders"), giving(2, "invoices")]);
    expect(screen.getByText("2 z nich mogą zmienić właściciela zasobu i tego, co poniżej.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Pokaż je" })).toBeInTheDocument();
  });
});

/** A suggestion to set the owner of the table `name`, the asset 1, to Data platform, where Toadie names `now`. */
function toData(name: string, now: Suggestion["current"]["owner"]) {
  const current = { text: null, origin: null, owner: null, transformation: null, toadieOwner: now };
  return suggestion({ id: 1, kind: "OWNER", action: "SET", text: null, owner: data, asset: table(1, name), table: null, current });
}

/** A `SAME` addition on the asset 1 after which Toadie names `then` in place of `now`. */
function moving(id: number, now: Suggestion["current"]["owner"], then: Suggestion["current"]["owner"]) {
  const reference = suggestedReference({ identifier: "orders", ownerEffect: { toadieOwnerNow: now, toadieOwnerThen: then } });
  return referenceSuggestion({ id, asset: table(1, "orders"), reference });
}

const DIFFERS = /other than the one Toadie/;

describe("an owner approved together with a reference of its asset", () => {
  const listed = () => screen.getAllByRole("listitem").map((item) => item.textContent);

  test("says which owner Toadie will name, apart from what the rows do on their own", async () => {
    bar([toData("orders", data), moving(2, data, payments)]);
    expect(
      screen.getByText(
        "1 of them sets an owner other than the one Toadie will name once these are approved, so its asset then waits under Owners to decide.",
      ),
    ).toBeInTheDocument();

    await userEvent.setup().click(screen.getByRole("button", { name: "Show them" }));

    const [alone, together] = screen.getAllByRole("list");
    expect(within(alone).getAllByRole("listitem")).toHaveLength(1);
    expect(screen.getByText("Approved together with the “Same as” suggestions among these:")).toBeInTheDocument();
    expect(within(together).getByRole("listitem")).toHaveTextContent(
      "billing.public.orders: Set the owner. Once the “Same as” suggestion for this asset among these is approved too, Toadie " +
        "will name Payments for it, so the asset then waits under Owners to decide until somebody chooses. Until then the " +
        "approved owner counts.",
    );
    expect(listed()).toHaveLength(2);
  });

  test("says nothing about a difference where Toadie will name the suggested owner", async () => {
    bar([toData("orders", payments), moving(2, payments, data)]);
    expect(screen.queryByText(DIFFERS)).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Show it" }));
    expect(listed()).toHaveLength(1);
    expect(screen.queryByText(/Approved together with/)).not.toBeInTheDocument();
  });

  test("counts with them a row that differs now, in one number", () => {
    bar([toData("orders", data), moving(2, data, payments), setting(3, "invoices")]);
    expect(
      screen.getByText(
        "2 of them set an owner other than the one Toadie will name once these are approved, so their assets then wait under Owners to decide.",
      ),
    ).toBeInTheDocument();
    expect(screen.getAllByText(DIFFERS)).toHaveLength(1);
  });

  test("says may where several references can change it, in its own number", async () => {
    bar([toData("orders", data), moving(2, data, payments), moving(3, data, null), setting(4, "invoices")]);
    expect(
      screen.getByText("1 of them sets an owner other than the one Toadie names, so its asset then waits under Owners to decide."),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "1 of them may set an owner other than the one Toadie will name once these are approved, so its asset may then wait " +
          "under Owners to decide.",
      ),
    ).toBeInTheDocument();

    await userEvent.setup().click(screen.getByRole("button", { name: "Show them" }));

    const lists = screen.getAllByRole("list");
    expect(within(lists[lists.length - 1]).getByRole("listitem")).toHaveTextContent(
      "Once the “Same as” suggestions for this asset among these are approved too, Toadie may name another owner for it: " +
        "what they do together is not worked out here. If it does, the asset waits under Owners to decide until somebody " +
        "chooses. Until then the approved owner counts.",
    );
  });

  test("speaks Polish about the owner Toadie will name", async () => {
    await i18n.changeLanguage("pl");
    bar([toData("orders", data), moving(2, data, payments)]);
    expect(
      screen.getByText(
        "1 z nich ustawia właściciela innego, niż wskaże Toadie po ich zatwierdzeniu, więc ten zasób trafi potem na listę " +
          "Właściciele do rozstrzygnięcia.",
      ),
    ).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Pokaż je" }));
    expect(screen.getByText("Zatwierdzane razem z propozycjami „To samo co” spośród nich:")).toBeInTheDocument();
    expect(listed()[1]).toContain(
      "Po zatwierdzeniu także propozycji „To samo co” dla tego zasobu, która jest wśród nich, Toadie wskaże dla niego " +
        "właściciela Payments, więc zasób trafi na listę Właściciele do rozstrzygnięcia",
    );
  });

  test("speaks Polish about what may differ", async () => {
    await i18n.changeLanguage("pl");
    bar([toData("orders", data), moving(2, data, payments), moving(3, data, null)]);
    expect(
      screen.getByText(
        "1 z nich może ustawić właściciela innego, niż wskaże Toadie po ich zatwierdzeniu, więc ten zasób może potem trafić " +
          "na listę Właściciele do rozstrzygnięcia.",
      ),
    ).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Pokaż je" }));
    expect(screen.getByText(/Toadie może wskazać dla niego innego właściciela/)).toBeInTheDocument();
  });
});
