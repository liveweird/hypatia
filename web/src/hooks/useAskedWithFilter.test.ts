import { describe, expect, test } from "vitest";
import { renderHook } from "@testing-library/react";
import { useAskedWithFilter } from "./useAskedWithFilter";

type Props = { applied: boolean; placeholder: boolean };
const render = (initial: Props) =>
  renderHook(({ applied, placeholder }: Props) => useAskedWithFilter(applied, placeholder), { initialProps: initial });

describe("useAskedWithFilter", () => {
  test("is what the answer on screen was asked with at the start", () => {
    expect(render({ applied: false, placeholder: false }).result.current).toBe(false);
    expect(render({ applied: true, placeholder: false }).result.current).toBe(true);
  });

  test("a filter that was cleared still reads as asked with it, until the unfiltered answer is the one on screen", () => {
    const { result, rerender } = render({ applied: true, placeholder: false });
    rerender({ applied: false, placeholder: true });
    expect(result.current).toBe(true);
    rerender({ applied: false, placeholder: false });
    expect(result.current).toBe(false);
  });

  test("a filter that was set still reads as asked without it, until the filtered answer is the one on screen", () => {
    const { result, rerender } = render({ applied: false, placeholder: false });
    rerender({ applied: true, placeholder: true });
    expect(result.current).toBe(false);
    rerender({ applied: true, placeholder: false });
    expect(result.current).toBe(true);
  });
});
