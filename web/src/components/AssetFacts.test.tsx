import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { column } from "../test/assetFixtures";
import { renderWithProviders } from "../test/render";
import AssetFacts from "./AssetFacts";

describe("AssetFacts", () => {
  it("shows what an enumeration allows, the first values at once and the rest on request", async () => {
    const values = Array.from({ length: 23 }, (_, i) => `state-${i}`);
    renderWithProviders(<AssetFacts asset={column({ allowedValues: values })} />);

    expect(screen.getByText("Allowed values")).toBeInTheDocument();
    expect(screen.getByText("state-19")).toBeInTheDocument();
    expect(screen.queryByText("state-20")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Show 3 more" }));
    expect(screen.getByText("state-22")).toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  it("says nothing of values for any other type", () => {
    renderWithProviders(<AssetFacts asset={column()} />);
    expect(screen.queryByText("Allowed values")).not.toBeInTheDocument();
  });
});
