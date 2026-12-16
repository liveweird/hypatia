import { screen, within } from "@testing-library/react";
import userEvent, { type UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { QueryVocabulary } from "../api/queries";
import { mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import GuidedQueryModal from "./GuidedQueryModal";

const text = (name: string, values: string[] | null = null) => ({ name, type: "STRING" as const, description: "", values });
const COLUMN_PROPERTIES = [
  text("name"),
  text("origin", ["MANUAL_INPUT", "TELEPATHY"]),
  text("brandNew"),
  { name: "byteLength", type: "NUMBER" as const, description: "", values: null },
  { name: "primaryKey", type: "BOOLEAN" as const, description: "", values: null },
];
const vocabulary: QueryVocabulary = {
  labels: [
    { name: "Table", kind: "TABLE", properties: [text("name")] },
    { name: "Column", kind: "COLUMN", properties: COLUMN_PROPERTIES },
  ],
  relationships: [],
  examples: [],
};

function open(replaces = false, respond: MockRoute["respond"] = { status: 200, body: vocabulary }) {
  vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/query/vocabulary", respond }]));
  const onUse = vi.fn();
  const onClose = vi.fn();
  renderWithProviders(<GuidedQueryModal opened replaces={replaces} onClose={onClose} onUse={onUse} />);
  return { user: userEvent.setup(), onUse, onClose };
}

type Scope = ReturnType<typeof within> | typeof screen;

async function pick(user: UserEvent, field: string, option: string, scope: Scope = screen) {
  await user.click(await scope.findByRole("combobox", { name: field }));
  await user.click(await screen.findByRole("option", { name: option }));
}

const use = (user: UserEvent) => user.click(screen.getByRole("button", { name: "Use this query" }));

describe("GuidedQueryModal", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("builds a question about a property and hands it over", async () => {
    const { user, onUse, onClose } = open();
    expect(await screen.findByText("The query appears here as you fill in the form.")).toBeInTheDocument();
    await pick(user, "Find", "Columns");
    await user.click(screen.getByRole("button", { name: "Add a condition" }));
    await pick(user, "Property", "Length in bytes");
    await pick(user, "Comparison", "is less than");
    await user.type(screen.getByRole("textbox", { name: "Value" }), "8");
    expect(screen.getByLabelText("The query")).toHaveTextContent("MATCH (a:Column) WHERE a.byteLength < 8 RETURN a");
    await use(user);
    expect(onUse).toHaveBeenCalledWith("MATCH (a:Column)\nWHERE a.byteLength < 8\nRETURN a");
    expect(onClose).toHaveBeenCalled();
  });

  it("points at what is missing only once somebody tries to use it", async () => {
    const { user, onUse } = open();
    await screen.findByRole("combobox", { name: "Find" });
    expect(screen.queryByText("Pick what to look for.")).not.toBeInTheDocument();
    await use(user);
    expect(screen.getByText("Pick what to look for.")).toBeInTheDocument();
    await pick(user, "Find", "Columns");
    await user.click(screen.getByRole("button", { name: "Add a condition" }));
    expect(screen.getByText("Pick a property.")).toBeInTheDocument();
    await pick(user, "Property", "Name");
    await use(user);
    expect(screen.getByText("Enter a value.")).toBeInTheDocument();
    expect(onUse).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: "Remove condition 1" }));
    expect(screen.queryByText("Enter a value.")).not.toBeInTheDocument();
  });

  it("offers the values a property has, in words where there are any, and reads unknown names as they are", async () => {
    const { user } = open();
    await pick(user, "Find", "Columns");
    await user.click(screen.getByRole("button", { name: "Add a condition" }));
    await pick(user, "Property", "Data origin");
    await user.click(screen.getByRole("combobox", { name: "Value" }));
    expect(await screen.findByRole("option", { name: "TELEPATHY" })).toBeInTheDocument();
    await user.click(screen.getByRole("option", { name: "Manual input" }));
    expect(screen.getByLabelText("The query")).toHaveTextContent("a.origin = 'MANUAL_INPUT'");
    await pick(user, "Comparison", "is empty");
    expect(screen.queryByRole("combobox", { name: "Value" })).not.toBeInTheDocument();
    await pick(user, "Property", "In the primary key");
    await pick(user, "Value", "No");
    expect(screen.getByLabelText("The query")).toHaveTextContent("NOT a.primaryKey");
    await pick(user, "Property", "brandNew");
    expect(screen.getByRole("combobox", { name: "Comparison" })).toHaveValue("contains");
  });

  it("asks by a connection, with its own conditions, through others and for none at all", async () => {
    const { user } = open(true);
    expect(await screen.findByText(/replaces the text in the editor/)).toBeInTheDocument();
    await pick(user, "Find", "Columns");
    await user.click(screen.getByRole("switch", { name: /By what they are connected to/ }));
    const query = () => screen.getByLabelText("The query").textContent;
    expect(query()).toContain("(a:Column)<-[:HAS]-(b:Table)");
    expect(screen.queryByRole("switch", { name: /Also through others/ })).not.toBeInTheDocument();
    await pick(user, "How", "are derived from");
    await user.click(screen.getByRole("switch", { name: /Also through others/ }));
    await pick(user, "Show", "Both");
    expect(query()).toBe("MATCH (a:Column)-[:DERIVED_FROM*]->(b:Column)\nRETURN a, b");
    await pick(user, "To what", "Tables and views");
    const other = within(screen.getByRole("group", { name: "And the other one" }));
    await user.click(other.getByRole("button", { name: "Add a condition" }));
    await pick(user, "Property", "Name", other);
    await user.type(other.getByRole("textbox", { name: "Value" }), "raw");
    await pick(user, "Connection", "There is none");
    expect(query()).toBe(
      "MATCH (a:Column)\nWHERE NOT EXISTS { (a)-[:DERIVED_FROM]->(b:Table) WHERE b.name =~ '(?i).*raw.*' }\nRETURN a",
    );
    expect(screen.queryByRole("combobox", { name: "Show" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("switch", { name: /By what they are connected to/ }));
    expect(query()).toBe("MATCH (a:Column)\nRETURN a");
  });

  it("says why there is no form", async () => {
    open(false, { status: 503, body: {} });
    expect(await screen.findByText("The form could not be loaded")).toBeInTheDocument();
  });

  it("takes eight conditions, refuses a question that is too long and can be left", async () => {
    const { user, onUse, onClose } = open();
    await pick(user, "Find", "Tables and views");
    const add = screen.getByRole("button", { name: "Add a condition" });
    for (let i = 0; i < 8; i += 1) await user.click(add);
    expect(add).toBeDisabled();
    for (let i = 8; i > 1; i -= 1) await user.click(screen.getByRole("button", { name: `Remove condition ${i}` }));
    await pick(user, "Property", "Name");
    expect(screen.getByText(/Upper and lower case make no difference/)).toBeInTheDocument();
    await user.click(screen.getByRole("textbox", { name: "Value" }));
    await user.paste("x".repeat(2000));
    expect(screen.getByText(/The query is too long/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalled();
    expect(onUse).not.toHaveBeenCalled();
  });
});
