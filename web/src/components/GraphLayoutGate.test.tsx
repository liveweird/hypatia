import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen } from "@testing-library/react";
import { renderWithProviders } from "../test/render";
import GraphLayoutGate from "./GraphLayoutGate";

describe("GraphLayoutGate, too large to lay out", () => {
  test("offers the coarser view where there is one", async () => {
    const onShowTopLevel = vi.fn();
    renderWithProviders(<GraphLayoutGate kind="tooLarge" onShowTopLevel={onShowTopLevel} />);
    await userEvent.setup().click(screen.getByRole("button"));
    expect(onShowTopLevel).toHaveBeenCalledOnce();
  });

  test("has no button without one, and says the text it is given", () => {
    renderWithProviders(<GraphLayoutGate kind="tooLarge" text="Choose a database." />);
    expect(screen.getByText("Choose a database.")).toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });
});
