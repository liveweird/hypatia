import { describe, expect, test, vi } from "vitest";
import { render } from "@testing-library/react";
import { useBeforeUnloadGuard } from "./useBeforeUnloadGuard";

function Probe({ dirty }: { dirty: boolean }) {
  useBeforeUnloadGuard(dirty);
  return null;
}

function dispatchBeforeUnload() {
  const event = new Event("beforeunload", { cancelable: true });
  const prevent = vi.spyOn(event, "preventDefault");
  window.dispatchEvent(event);
  return prevent;
}

describe("useBeforeUnloadGuard", () => {
  test("prevents beforeunload only while dirty, following the latest value across rerenders", () => {
    const { rerender, unmount } = render(<Probe dirty={false} />);
    expect(dispatchBeforeUnload()).not.toHaveBeenCalled();
    rerender(<Probe dirty />);
    expect(dispatchBeforeUnload()).toHaveBeenCalled();
    rerender(<Probe dirty={false} />);
    expect(dispatchBeforeUnload()).not.toHaveBeenCalled();
    rerender(<Probe dirty />);
    expect(dispatchBeforeUnload()).toHaveBeenCalled();
    // Unmounted while dirty: the listener goes with the tree.
    unmount();
    expect(dispatchBeforeUnload()).not.toHaveBeenCalled();
  });
});
