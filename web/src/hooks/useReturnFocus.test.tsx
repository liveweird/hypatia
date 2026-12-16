import { describe, expect, test, vi } from "vitest";
import { renderHook } from "@testing-library/react";
import { useReturnFocus } from "./useReturnFocus";

/** Runs the animation frame the hook waits for. */
const frame = () => new Promise((resolve) => requestAnimationFrame(resolve));

function button(label: string): HTMLButtonElement {
  const element = document.createElement("button");
  element.textContent = label;
  document.body.append(element);
  return element;
}

describe("useReturnFocus", () => {
  test("gives the focus back to what had it when the dialog opened", async () => {
    const opener = button("opener");
    const other = button("other");
    opener.focus();
    const { result } = renderHook(() => useReturnFocus());
    result.current.remember();
    other.focus();
    result.current.restore(() => other);
    await frame();
    expect(opener).toHaveFocus();
    opener.remove();
    other.remove();
  });

  test("when what had it is gone (a row that was decided), the fallback has it, and only then is the fallback asked", async () => {
    const opener = button("opener");
    const fallback = button("fallback");
    opener.focus();
    const { result } = renderHook(() => useReturnFocus());
    result.current.remember();
    opener.remove();
    const find = vi.fn(() => fallback);
    result.current.restore(find);
    await frame();
    expect(find).toHaveBeenCalledOnce();
    expect(fallback).toHaveFocus();
    fallback.remove();
  });

  test("a restore without a remembered opener goes to the fallback, and a fallback that finds nothing does nothing", async () => {
    const fallback = button("fallback");
    const { result } = renderHook(() => useReturnFocus());
    result.current.restore(() => fallback);
    await frame();
    expect(fallback).toHaveFocus();
    result.current.restore(() => null);
    await frame();
    expect(fallback).toHaveFocus();
    fallback.remove();
  });
});
