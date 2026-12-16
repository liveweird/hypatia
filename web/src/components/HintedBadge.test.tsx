import { describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import HintedBadge from "./HintedBadge";
import { renderWithProviders, screen } from "../test/render";

describe("HintedBadge", () => {
  test("is reached with the keyboard, shows its hint there, and is described by it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<HintedBadge color="orange" label="Changed since" hint="Somebody changed this." />);
    const badge = screen.getByText("Changed since").closest<HTMLElement>(".mantine-Badge-root")!;
    await user.tab();
    expect(badge).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent("Somebody changed this.");
    expect(badge).toHaveAccessibleDescription("Somebody changed this.");
  });

  test("keeps the words out of the page for a screen reader that reads on, and so out of every row", () => {
    renderWithProviders(<HintedBadge color="teal" label="Ready" hint="Nothing stands in the way." />);
    expect(screen.getByText("Nothing stands in the way.")).toHaveAttribute("hidden");
  });
});
