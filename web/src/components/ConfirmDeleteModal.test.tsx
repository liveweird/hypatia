import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { act, renderWithProviders, screen, waitFor, within } from "../test/render";
import ConfirmDeleteModal from "./ConfirmDeleteModal";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

function Harness({ remove }: { remove: () => Promise<void> }) {
  const confirm = useDeleteConfirm<string>({ mutationFn: remove, onSuccess: () => {} });
  return (
    <>
      <button type="button" onClick={() => confirm.requestDelete("orders")}>
        Open
      </button>
      <ConfirmDeleteModal confirm={confirm} title="Delete it?" errorTitle="Not deleted" body={(name) => `Delete ${name}?`} />
    </>
  );
}

/** As a browser may with a button that is disabled while it waits; happy-dom leaves the focus on it, and will not blur it. */
const loseTheKeyboard = () =>
  act(() => {
    const passing = document.body.appendChild(document.createElement("input"));
    passing.focus();
    passing.remove();
  });

describe("ConfirmDeleteModal", () => {
  test("breaks a long name instead of cutting it off at the edge", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness remove={() => Promise.resolve()} />);
    await user.click(screen.getByRole("button", { name: "Open" }));
    expect(await screen.findByText("Delete orders?")).toHaveStyle({ overflowWrap: "anywhere" });
  });

  test("gives the keyboard back to the confirm button after a failure", async () => {
    const user = userEvent.setup();
    let fail: (error: Error) => void = () => {};
    renderWithProviders(
      <Harness
        remove={() =>
          new Promise<void>((_resolve, reject) => {
            fail = reject;
          })
        }
      />,
    );
    await user.click(screen.getByRole("button", { name: "Open" }));
    const dialog = await screen.findByRole("dialog", { name: "Delete it?" });
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    await loseTheKeyboard();
    expect(document.body).toHaveFocus();
    await act(async () => fail(new Error("no")));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Not deleted");
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Delete" })).toHaveFocus());
  });
});
