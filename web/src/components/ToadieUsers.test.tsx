import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import { afterEach, describe, expect, test } from "vitest";
import type { ToadieReference, ToadieUser } from "../api/toadie";
import i18n from "../i18n";
import { toadieReference } from "../test/assetFixtures";
import { renderWithProviders } from "../test/render";
import ToadieUsers from "./ToadieUsers";

afterEach(async () => {
  await i18n.changeLanguage("en");
});

const ADDRESS = "https://toadie.example.test";

const user = (identifier: string, overrides: Partial<ToadieUser> = {}): ToadieUser => ({
  blueprint: "service",
  identifier,
  title: null,
  teams: [],
  relations: ["uses"],
  ...overrides,
});

const users = (count: number) => Array.from({ length: count }, (_, i) => user(`s${i + 1}`));

const draw = (overrides: Partial<ToadieReference>) =>
  renderWithProviders(<ToadieUsers reference={toadieReference({ toadieState: "CURRENT", ...overrides })} address={ADDRESS} />);

describe("Who uses an entity, according to Toadie", () => {
  test("lists each with a link into Toadie, its keys under a title, its teams and the relations", () => {
    draw({
      usedByTotal: 2,
      usedBy: [
        user("checkout", {
          title: "Checkout service",
          teams: [
            { identifier: "payments", title: "Payments squad" },
            { identifier: "platform", title: null },
          ],
          relations: ["consumes_datasets", "uses"],
        }),
        user("it's+1"),
      ],
    });
    const list = screen.getByRole("list", { name: "Uses it, according to Toadie:" });
    const [first, second] = within(list).getAllByRole("listitem");
    expect(first).toHaveTextContent("Checkout service, Payments squad, platform (consumes_datasets, uses)");
    expect(within(first).getByText("service / checkout")).toBeInTheDocument();
    const link = within(first).getByRole("link", { name: "Open Checkout service, service / checkout in Toadie" });
    expect(link).toHaveAttribute("href", `${ADDRESS}/entities/service/checkout`);
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    // With no title the two keys are the name, once.
    expect(second).toHaveTextContent("service / it's+1 (uses)");
    expect(within(second).getAllByText("service / it's+1")).toHaveLength(1);
    expect(within(second).getByRole("link")).toHaveAttribute("href", `${ADDRESS}/entities/service/it%27s%2B1`);
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(screen.queryByText(/more in Toadie/)).not.toBeInTheDocument();
  });

  test("shows what a title hides, and keeps it out of the name of the link", () => {
    draw({ usedByTotal: 1, usedBy: [user("a", { title: "Bad\u202Ename", teams: [{ identifier: "t", title: "\u200B" }] })] });
    expect(within(screen.getByRole("listitem")).getByRole("img")).toHaveAttribute("data-code", "U+202E");
    expect(screen.getByRole("link")).toHaveAccessibleName("Open Badname, service / a in Toadie");
    // A team whose title has nothing to be seen goes by its identifier.
    expect(screen.getByRole("listitem")).toHaveTextContent(", t (uses)");
  });

  test("says that Toadie names nobody for 0 only, and nothing where nothing is known", () => {
    const { unmount } = draw({ usedByTotal: 0 });
    expect(screen.getByText("Toadie names nobody who uses it.")).toBeInTheDocument();
    expect(screen.queryByRole("list")).not.toBeInTheDocument();
    unmount();
    draw({ usedByTotal: null });
    expect(screen.queryByText(/Toadie/)).not.toBeInTheDocument();
    expect(screen.queryByRole("list")).not.toBeInTheDocument();
  });

  test("folds a long list, with one button that keeps the keyboard", async () => {
    const actor = userEvent.setup();
    draw({ usedByTotal: 8, usedBy: users(8) });
    expect(screen.getAllByRole("listitem")).toHaveLength(5);
    const button = screen.getByRole("button", { name: "Show all 8" });
    expect(button).toHaveAttribute("aria-expanded", "false");
    expect(button).toHaveAttribute("aria-controls", screen.getByRole("list").id);
    button.focus();
    await actor.keyboard("{Enter}");
    expect(screen.getAllByRole("listitem")).toHaveLength(8);
    expect(button).toHaveFocus();
    expect(button).toHaveAccessibleName("Show fewer");
    expect(button).toHaveAttribute("aria-expanded", "true");
    await actor.keyboard(" ");
    expect(screen.getAllByRole("listitem")).toHaveLength(5);
    expect(button).toHaveFocus();
  });

  test("does not fold five", () => {
    draw({ usedByTotal: 5, usedBy: users(5) });
    expect(screen.getAllByRole("listitem")).toHaveLength(5);
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  test("says how many more Toadie has than were sent, under the whole list", async () => {
    const actor = userEvent.setup();
    draw({ usedByTotal: 62, usedBy: users(50) });
    expect(screen.queryByText("and 12 more in Toadie")).not.toBeInTheDocument();
    await actor.click(screen.getByRole("button", { name: "Show all 50" }));
    expect(screen.getAllByRole("listitem")).toHaveLength(50);
    expect(screen.getByText("and 12 more in Toadie")).toBeInTheDocument();
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    const { unmount } = draw({ usedByTotal: 8, usedBy: users(8) });
    expect(screen.getByRole("list", { name: "Używają tego, według Toadie:" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Pokaż wszystkie (8)" })).toBeInTheDocument();
    unmount();
    draw({ usedByTotal: 0 });
    expect(screen.getByText("Toadie nie wskazuje nikogo, kto tego używa.")).toBeInTheDocument();
  });
});
