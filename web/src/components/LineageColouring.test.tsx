import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import { ownerRef } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { shopLineage } from "../test/lineageFixtures";
import { renderWithProviders } from "../test/render";
import type { ColourBy } from "../utils/colourings";
import { colouringOf } from "../utils/lineageColours";
import { toLineageModel } from "../utils/lineageGraph";
import LineageColouring from "./LineageColouring";

function draw(by: ColourBy, overrides: Parameters<typeof shopLineage>[0] = {}, key: string | null = null) {
  const onChange = vi.fn();
  const model = toLineageModel(shopLineage(overrides));
  renderWithProviders(<LineageColouring model={model} colouring={colouringOf(model, by, key)} onChange={onChange} />);
  return onChange;
}

const CLASSIFIED = {
  classifications: [
    { classification: classificationRef(), tableIds: [], columnIds: [12], toCheck: [{ fromId: 12, toId: 32 }], exempt: [] },
    { classification: classificationRef({ id: 2, key: "pci", name: "PCI" }), tableIds: [4], columnIds: [], toCheck: [], exempt: [] },
  ],
};
const options = async () => {
  await userEvent.setup().click(screen.getByRole("combobox", { name: "Colouring" }));
  return (await screen.findAllByRole("option")).map((option) => option.textContent);
};
const PLAIN = ["No colouring", "What happens to the data", "Owner"];

const legend = () => within(screen.getByRole("list", { name: "Legend" })).getAllByRole("listitem").map((item) => item.textContent);
const SENTENCE = "A line points in the direction the data flows. ×n on a line: that many column links are behind it.";

describe("the colouring of the lineage", () => {
  test("without one the legend is the sentence alone", () => {
    draw("none");
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("No colouring");
    expect(legend()).toEqual([SENTENCE]);
  });

  test("by what happens to the data names every kind of line", () => {
    draw("transformation", { linksTruncated: true });
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("What happens to the data");
    expect(legend()).toEqual([
      SENTENCE,
      "Copied as is",
      "Transformed",
      "Aggregated",
      "Not stated",
      "Several links that differ",
      "Only the links that were loaded count here.",
    ]);
  });

  test("by owner names each owner with its tables, then those without one", () => {
    draw("owner", { owners: [{ owner: ownerRef(), tableIds: [1] }] });
    expect(legend()).toEqual([
      SENTENCE,
      "Payments squad, tables: 1",
      "No owner, tables: 3",
      "A line has the colour of the owner of the table it leaves. The 7 owners with the most tables in this picture have a colour of their own.",
    ]);
  });

  test("by owner counts the tables of the owners past the seventh together", () => {
    const tables = Array.from({ length: 9 }, (_, index) => ({ ...shopLineage().tables[0]!, id: index + 1, name: `t${index}`, columns: [] }));
    draw("owner", {
      tables,
      owners: tables.map((table) => ({ owner: ownerRef({ id: table.id, key: `k${table.id}`, name: `Team ${table.id}` }), tableIds: [table.id] })),
    });
    expect(legend()).toContain("Other owners, tables: 2");
    expect(legend().join()).not.toContain("No owner");
  });

  test("offers the plain colourings and hands on the choice, which picking it again does not undo", async () => {
    const user = userEvent.setup();
    const onChange = draw("owner");
    const select = screen.getByRole("combobox", { name: "Colouring" });
    await user.click(select);
    await screen.findAllByRole("option");
    await user.click(screen.getByRole("option", { name: "What happens to the data" }));
    expect(onChange).toHaveBeenLastCalledWith("transformation", null);
    onChange.mockClear();
    await user.click(select);
    await user.click(await screen.findByRole("option", { name: "Owner" }));
    expect(onChange).not.toHaveBeenCalledWith("none", null);
  });

  test("offers each classification of the answer, with what is to check of it, and hands on its key", async () => {
    const user = userEvent.setup();
    const onChange = draw("none", CLASSIFIED);
    expect(await options()).toEqual([...PLAIN, "GDPR, to check: 1", "PCI"]);
    // The heading says what they are.
    expect(screen.getByText("Classification")).toBeInTheDocument();
    await user.click(screen.getByRole("option", { name: "PCI" }));
    expect(onChange).toHaveBeenLastCalledWith("classification", "pci");
  });

  test("by a classification the legend says both signs", () => {
    draw("classification", { ...CLASSIFIED, linksTruncated: true }, "gdpr");
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("GDPR, to check: 1");
    expect(legend()).toEqual([
      SENTENCE,
      "Marked GDPR",
      "To check (\"!\" on a line): made from marked data, not marked itself",
      "Only the links that were loaded count here.",
    ]);
  });

  test("keeps a key nothing shown carries, as itself, and says so", async () => {
    draw("classification", CLASSIFIED, "secret");
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("secret");
    expect(legend()).toEqual([SENTENCE, "Nothing shown here carries secret."]);
    expect(await options()).toContain("secret");
  });

  test("a classification without a key is no colouring", () => {
    draw("classification", CLASSIFIED);
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("No colouring");
    expect(legend()).toEqual([SENTENCE]);
  });

  test("says when there are too many marks to draw any, and offers none", async () => {
    draw("classification", { classificationsTruncated: true }, "gdpr");
    expect(screen.getByRole("alert")).toHaveTextContent("Too many classifications for one picture");
    expect(legend()).toEqual([SENTENCE]);
    expect(screen.getByRole("alert")).toHaveTextContent("Choose a database in the filters, or focus on a table.");
    expect(await options()).toEqual([...PLAIN, "gdpr", "Too many classifications for one picture"]);
    expect(screen.getByRole("option", { name: "Too many classifications for one picture" })).toHaveAttribute("data-combobox-disabled");
  });

  test("under a focus the way to draw them is fewer steps", () => {
    draw("classification", { classificationsTruncated: true, focusId: 3 }, "gdpr");
    expect(screen.getByRole("alert")).toHaveTextContent("Take fewer steps.");
    expect(screen.getByRole("alert")).not.toHaveTextContent("Choose a database");
  });

  test("says when nothing is classified", async () => {
    draw("none");
    expect(await options()).toEqual([...PLAIN, "Nothing shown here carries a classification"]);
  });
});
