import { describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import SyncRunBadge from "./SyncRunBadge";
import { syncRun } from "../test/databaseFixtures";
import { renderWithProviders, screen } from "../test/render";

const REASON = "The server refused the user name or password.";
const failed = syncRun({ status: "FAILED", problem: "AUTHENTICATION_FAILED" });

const badgeOf = (label: string) => screen.getByText(label).closest<HTMLElement>(".mantine-Badge-root")!;

describe("SyncRunBadge", () => {
  test("a failed import is reached with the keyboard, says why there, and is described by it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<SyncRunBadge run={failed} />);
    await user.tab();
    expect(badgeOf("Failed")).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(REASON);
    expect(badgeOf("Failed")).toHaveAccessibleDescription(REASON);
  });

  test("an import that did not fail has no hint and no tab stop", async () => {
    const user = userEvent.setup();
    renderWithProviders(<SyncRunBadge run={syncRun({ status: "SUCCEEDED", problem: null })} />);
    await user.tab();
    expect(document.body).toHaveFocus();
    expect(badgeOf("Succeeded")).not.toHaveAccessibleDescription();
  });

  test("a failed import without a named problem has no hint to reach", async () => {
    const user = userEvent.setup();
    renderWithProviders(<SyncRunBadge run={syncRun({ status: "FAILED", problem: null })} />);
    await user.tab();
    expect(document.body).toHaveFocus();
  });

  test("where the reason is written out beside it, the badge stays out of the tab order", async () => {
    const user = userEvent.setup();
    renderWithProviders(<SyncRunBadge run={failed} explained />);
    await user.tab();
    expect(document.body).toHaveFocus();
    expect(screen.queryByText(REASON)).not.toBeInTheDocument();
    expect(badgeOf("Failed")).not.toHaveAccessibleDescription();
  });

  test("where the row has a way to the written reason, the badge takes no tab stop and the reason is text beside it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<SyncRunBadge run={failed} tabStop={false} />);
    await user.tab();
    expect(document.body).toHaveFocus();
    expect(screen.getByText(`(${REASON})`)).toBeInTheDocument();
  });

  test("an import that stopped at its limit says it was sampled, and a failed or complete one does not", () => {
    const sampled = { ...syncRun().summary, sampled: true };
    const { rerender } = renderWithProviders(<SyncRunBadge run={syncRun({ summary: sampled })} />);
    expect(screen.getByText("Sampled")).toBeInTheDocument();
    rerender(<SyncRunBadge run={syncRun({ summary: sampled, status: "FAILED", problem: null })} />);
    expect(screen.queryByText("Sampled")).not.toBeInTheDocument();
    rerender(<SyncRunBadge run={syncRun()} />);
    expect(screen.queryByText("Sampled")).not.toBeInTheDocument();
  });
});
