import { useState } from "react";
import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import ConfirmActionModal from "./ConfirmActionModal";
import { renderWithProviders, screen, waitFor, within } from "../test/render";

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

describe("ConfirmActionModal", () => {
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
