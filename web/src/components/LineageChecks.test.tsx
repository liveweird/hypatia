import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import { classificationRef } from "../test/databaseFixtures";
import { lineage, lineageColumn, lineageLink, lineageTable, shopLineage } from "../test/lineageFixtures";
import { renderWithProviders } from "../test/render";
import { classificationMarks } from "../utils/lineageColours";
import { tableLabels, toLineageModel } from "../utils/lineageGraph";
import LineageChecks from "./LineageChecks";

/** `columnIds` marked, and the pairs (source, result) that the server lists to check for them. */
const marking = (columnIds: number[], ...toCheck: [number, number][]) => [
  { classification: classificationRef(), tableIds: [], columnIds, toCheck: toCheck.map(([fromId, toId]) => ({ fromId, toId })), exempt: [] },
];

async function open(answer: Parameters<typeof toLineageModel>[0]) {
  const user = userEvent.setup();
  const onSelect = vi.fn();
  const model = toLineageModel(answer);
  renderWithProviders(
    <LineageChecks model={model} labels={tableLabels(model)} marks={classificationMarks(model, "gdpr")} name="GDPR" onSelect={onSelect} />,
  );
  const toggle = screen.getByRole("button", { name: /^Results to check/ });
  expect(toggle).toHaveAttribute("aria-expanded", "false");
  await user.click(toggle);
  return { user, onSelect, section: screen.getByRole("region", { name: /^Results to check/ }) };
}

describe("the results to check", () => {
  test("are counted, explained and listed, and a choice selects the pair", async () => {
    const { user, onSelect, section } = await open(shopLineage({ classifications: marking([12], [12, 32]) }));
    expect(within(section).getByRole("button", { name: "Results to check (1)" })).toHaveAttribute("aria-expanded", "true");
    expect(section).toHaveTextContent("Each is made from a column marked GDPR and is not marked itself. Check it");
    expect(section).not.toHaveTextContent("Only the links that were loaded");
    await user.click(within(section).getByRole("button", { name: "orders.customer_id to order_totals.customer_id" }));
    expect(onSelect).toHaveBeenCalledWith({ kind: "pair", flow: "1:3", pair: "12:32" });
  });

  test("lead to the list of the whole catalog for the classification drawn", async () => {
    const { section } = await open(shopLineage({ classifications: marking([12], [12, 32]) }));
    expect(within(section).getByRole("link", { name: "All results to check for GDPR in the catalog" })).toHaveAttribute(
      "href",
      "/results-to-check?classification=gdpr",
    );
  });

  test("count results, as the boxes do, and list each pair that leads to one", async () => {
    const { section } = await open(shopLineage({ classifications: marking([11, 21], [11, 31], [21, 31]) }));
    expect(section).toHaveAccessibleName("Results to check (1)");
    expect(within(section).getAllByRole("listitem").map((item) => item.textContent)).toEqual([
      "orders.id to order_totals.order_id",
      "order_items.order_id to order_totals.order_id",
    ]);
  });

  test("say when there is none, and that only what was loaded counts", async () => {
    const { section } = await open(shopLineage({ classifications: marking([22]), linksTruncated: true }));
    expect(section).toHaveTextContent("Results to check (0)");
    expect(section).toHaveTextContent(
      "Nothing to check among the links between columns shown here. A flow that names no columns is not checked, and a result that is only aggregated is left out.",
    );
    expect(section).toHaveTextContent("Only the links that were loaded count here.");
    expect(within(section).queryByRole("listitem")).not.toBeInTheDocument();
  });

  test("list apart the pairs that are said not to need it, so that the decision can be reached", async () => {
    const [entry] = marking([11, 21], [21, 31]);
    const { user, onSelect, section } = await open(
      shopLineage({ classifications: [{ ...entry, exempt: [{ id: 7, fromId: 11, toId: 31 }] }] }),
    );
    expect(section).toHaveAccessibleName("Results to check (1)");
    const decided = within(section).getByRole("list", { name: "Checked, GDPR not needed (1)" });
    expect(within(decided).getAllByRole("listitem").map((item) => item.textContent)).toEqual(["orders.id to order_totals.order_id"]);
    expect(section).toHaveTextContent("either mark the result too or say that it does not need GDPR.");
    await user.click(within(decided).getByRole("button", { name: "orders.id to order_totals.order_id" }));
    expect(onSelect).toHaveBeenCalledWith({ kind: "pair", flow: "1:3", pair: "11:31" });
  });

  test("with nothing left to check, the decided ones are still listed", async () => {
    const [entry] = marking([11]);
    const { section } = await open(shopLineage({ classifications: [{ ...entry, exempt: [{ id: 7, fromId: 11, toId: 31 }] }] }));
    expect(section).toHaveTextContent("Nothing to check among the links between columns shown here.");
    expect(within(section).getByRole("list", { name: "Checked, GDPR not needed (1)" })).toBeInTheDocument();
  });

  test("lists at most two hundred and counts the rest", async () => {
    const columns = (base: number) => Array.from({ length: 201 }, (_, i) => lineageColumn({ id: base + i, name: `c${i}` }));
    const { section } = await open(
      lineage({
        tables: [lineageTable({ id: 1, name: "a", columns: columns(1000) }), lineageTable({ id: 2, name: "b", columns: columns(2000) })],
        flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: 201 }],
        links: columns(1000).map((column, i) => lineageLink(i + 1, column.id, 2000 + i, { fromTableId: 1, toTableId: 2 })),
        classifications: [
          {
            classification: classificationRef(),
            tableIds: [1],
            columnIds: [],
            toCheck: columns(1000).map((column, i) => ({ fromId: column.id, toId: 2000 + i })),
            exempt: [],
          },
        ],
      }),
    );
    expect(within(section).getAllByRole("listitem")).toHaveLength(200);
    expect(section).toHaveTextContent("The first 200 of 201 are listed.");
  });
});
