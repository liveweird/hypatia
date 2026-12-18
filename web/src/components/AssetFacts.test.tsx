import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { asset, column } from "../test/assetFixtures";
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

  it("tells a key pattern what its keys are and whether they expire, and a table nothing of the kind", () => {
    const { unmount } = renderWithProviders(
      <AssetFacts asset={asset({ tableType: "KEY_PATTERN", dataType: "hash+string (ttl: mixed)" })} />,
    );
    expect(screen.getByText("Data type")).toBeInTheDocument();
    expect(screen.getByText("hash+string (ttl: mixed)")).toBeInTheDocument();
    unmount();
    renderWithProviders(<AssetFacts asset={asset()} />);
    expect(screen.queryByText("Data type")).not.toBeInTheDocument();
  });
});
