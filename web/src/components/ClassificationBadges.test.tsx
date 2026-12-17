import { describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import ClassificationBadges from "./ClassificationBadges";
import { classificationRef } from "../test/databaseFixtures";
import { renderWithProviders, screen } from "../test/render";

const gdpr = classificationRef({ id: 1, key: "gdpr", name: "GDPR", color: "orange" });
const pci = classificationRef({ id: 2, key: "pci", name: "PCI DSS", color: "red" });
const INHERITED = "Inherited from a level above";
const FROM_COLUMNS = "Found on its columns";

const badgeOf = (label: string) => screen.getByText(label).closest<HTMLElement>(".mantine-Badge-root")!;

describe("ClassificationBadges", () => {
  test("an inherited classification is reached with the keyboard, says so there, and is described by it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<ClassificationBadges own={[gdpr]} inherited={[pci]} />);
    await user.tab();
    expect(badgeOf("PCI DSS")).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(INHERITED);
    expect(badgeOf("PCI DSS")).toHaveAccessibleDescription(INHERITED);
  });

  test("so is one found on the columns of a table, and the asset's own classification is no tab stop", async () => {
    const user = userEvent.setup();
    renderWithProviders(<ClassificationBadges own={[gdpr]} fromColumns={[pci]} />);
    expect(badgeOf("GDPR")).not.toHaveAttribute("tabindex");
    await user.tab();
    expect(badgeOf("PCI DSS")).toHaveFocus();
    expect(badgeOf("PCI DSS")).toHaveAccessibleDescription(FROM_COLUMNS);
    await user.tab();
    expect(document.body).toHaveFocus();
  });

  test("a list row takes no tab stop for it, and the reader of the row still hears why the badge is outlined", async () => {
    const user = userEvent.setup();
    renderWithProviders(<ClassificationBadges own={[gdpr]} inherited={[pci]} tabStops={false} />);
    await user.tab();
    expect(document.body).toHaveFocus();
    expect(badgeOf("PCI DSS")).not.toHaveAttribute("tabindex");
    expect(screen.getByText(`(${INHERITED})`)).toBeInTheDocument();
    expect(screen.getByText(`(${INHERITED})`)).not.toHaveAttribute("hidden");
  });

  test("no outlined badge, no hint", () => {
    renderWithProviders(<ClassificationBadges own={[gdpr]} tabStops={false} />);
    expect(screen.queryByText(INHERITED)).not.toBeInTheDocument();
  });
});
