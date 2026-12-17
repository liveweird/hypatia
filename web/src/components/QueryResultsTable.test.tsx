import { describe, expect, test } from "vitest";
import { within } from "@testing-library/react";
import QueryResultsTable from "./QueryResultsTable";
import { asset } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { renderWithProviders, screen } from "../test/render";

describe("QueryResultsTable", () => {
  test("an inherited classification is no tab stop of its row, and why it is outlined is text for a screen reader", () => {
    const inherited = classificationRef({ id: 2, key: "pci", name: "PCI DSS", color: "red" });
    renderWithProviders(<QueryResultsTable label="Query results" rows={[asset({ inheritedClassifications: [inherited] })]} />);
    const row = within(screen.getByRole("table", { name: "Query results" })).getByText("invoices").closest("tr")!;
    expect(within(row).getByText("PCI DSS").closest(".mantine-Badge-root")).not.toHaveAttribute("tabindex");
    expect(within(row).getByText("(Inherited from a level above)")).toBeInTheDocument();
  });
});
