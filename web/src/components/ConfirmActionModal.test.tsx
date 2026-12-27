import { useState } from "react";
import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import ConfirmActionModal from "./ConfirmActionModal";
import { act, renderWithProviders, screen, waitFor, within } from "../test/render";

function renderModal(props: Partial<Parameters<typeof ConfirmActionModal>[0]> = {}) {
  const onConfirm = vi.fn();
  const onClose = vi.fn();
  renderWithProviders(
    <ConfirmActionModal
      opened
      onClose={onClose}
      title="Revoke this key?"
      message="The key stops working."
      cancelLabel="Cancel"
      confirmLabel="Revoke"
      onConfirm={onConfirm}
      {...props}
    />,
  );
  return { onConfirm, onClose };
}

/** As a browser may with a button that is disabled while it waits; happy-dom leaves the focus on it, and will not blur it. */
const loseTheKeyboard = () =>
  act(() => {
    const passing = document.body.appendChild(document.createElement("input"));
    passing.focus();
    passing.remove();
  });

/** A dialog whose action fails when the test presses the button that stands for the answer. */
function Failing({ repeatable }: { repeatable: boolean }) {
  const [state, setState] = useState<"idle" | "waiting" | "failed">("idle");
  return (
    <ConfirmActionModal
      opened
      onClose={() => {}}
      title="Revoke this key?"
      message={
        <button type="button" onClick={() => setState("failed")}>
          answer
        </button>
      }
      cancelLabel="Cancel"
      confirmLabel="Revoke"
      loading={state === "waiting"}
      confirmDisabled={state === "failed" && !repeatable}
      error={state === "failed" ? { title: "Revoking failed", message: "No." } : null}
      onConfirm={() => setState("waiting")}
    />
  );
}

describe("ConfirmActionModal", () => {
  test("breaks a long name instead of cutting it off at the edge", () => {
    renderModal({ message: "warehouse.public.a_table_with_a_long_name.and_a_column" });
    expect(screen.getByText(/^warehouse/)).toHaveStyle({ overflowWrap: "anywhere" });
  });

  test.each([
    ["the confirm button, where it can be tried again", true, "Revoke"],
    ["cancel, where asking again would be answered the same", false, "Cancel"],
  ])("after a failure the keyboard goes back to %s", async (_where, repeatable, button) => {
    const user = userEvent.setup();
    renderWithProviders(<Failing repeatable={repeatable} />);
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    await loseTheKeyboard();
    act(() => within(dialog).getByText("answer").click());
    // The click of the script moves no focus: what has it now was given by the dialog.
    await waitFor(() => expect(within(dialog).getByRole("button", { name: button })).toHaveFocus());
    expect(within(dialog).getByRole("button", { name: "Revoke" }).hasAttribute("disabled")).toBe(!repeatable);
  });

  test("shows no error until an action failed", async () => {
    renderModal();
    const dialog = await screen.findByRole("dialog", { name: "Revoke this key?" });
    expect(within(dialog).queryByRole("alert")).not.toBeInTheDocument();
  });

  test("shows the error of a failed action inside the dialog, which stays open; a second confirm tries again and closes it", async () => {
    const user = userEvent.setup();
    const attempts: number[] = [];
    function Harness() {
      const [opened, setOpened] = useState(true);
      const [error, setError] = useState<{ title: string; message: string } | null>(null);
      return (
        <ConfirmActionModal
          opened={opened}
          onClose={() => setOpened(false)}
          title="Revoke this key?"
          message="The key stops working."
          cancelLabel="Cancel"
          confirmLabel="Revoke"
          error={error}
          onConfirm={() => {
            attempts.push(attempts.length + 1);
            if (attempts.length === 1) setError({ title: "Revoking failed", message: "Try again." });
            else {
              setError(null);
              setOpened(false);
            }
          }}
        />
      );
    }
    renderWithProviders(<Harness />);
    const dialog = await screen.findByRole("dialog", { name: "Revoke this key?" });

    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    const alert = within(dialog).getByRole("alert");
    expect(alert).toHaveTextContent("Revoking failed");
    expect(alert).toHaveTextContent("Try again.");
    expect(within(dialog).getByRole("button", { name: "Revoke" })).toBeEnabled();

    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    expect(attempts).toEqual([1, 2]);
    await waitFor(() => expect(screen.queryByRole("dialog", { name: "Revoke this key?" })).not.toBeInTheDocument());
  });
});
