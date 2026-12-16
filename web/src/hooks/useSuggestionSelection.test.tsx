import { describe, expect, test } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { DECISION_LIMIT, type Suggestion } from "../api/suggestions";
import { suggestion } from "../test/suggestionFixtures";
import { useSuggestionSelection } from "./useSuggestionSelection";

const rowsOf = (...ids: number[]) => ids.map((id) => suggestion({ id }));
const idsOf = (selected: ReadonlyArray<Suggestion>) => selected.map((row) => row.id);

type Props = { scope: string; listKey: string; rows: Suggestion[] | undefined };
const render = (initial: Props) => renderHook((props: Props) => useSuggestionSelection(props), { initialProps: initial });

describe("useSuggestionSelection", () => {
  test("ticks and unticks one row, and many at once", () => {
    const rows = rowsOf(1, 2, 3);
    const { result } = render({ scope: "a", listKey: "1", rows });
    act(() => result.current.toggle(rows[0]));
    expect(idsOf(result.current.selected)).toEqual([1]);
    act(() => result.current.set(rows, true));
    expect(idsOf(result.current.selected)).toEqual([1, 2, 3]);
    act(() => result.current.toggle(rows[1]));
    expect(idsOf(result.current.selected)).toEqual([1, 3]);
    act(() => result.current.set(rows, false));
    expect(result.current.selected).toEqual([]);
  });

  test("another filter set starts again: the rows of another list are not on screen", () => {
    const rows = rowsOf(1, 2);
    const { result, rerender } = render({ scope: "a", listKey: "1", rows });
    act(() => result.current.set(rows, true));
    rerender({ scope: "b", listKey: "1", rows: undefined });
    expect(result.current.selected).toEqual([]);
    expect(result.current.has(1)).toBe(false);
  });

  test("a row that was on the page and is not any more leaves; a row on another page stays", () => {
    const first = rowsOf(1, 2, 3);
    const { result, rerender } = render({ scope: "a", listKey: "1", rows: first });
    act(() => result.current.set(first, true));
    // the same page, after 2 was decided elsewhere
    rerender({ scope: "a", listKey: "1", rows: [first[0], first[2]] });
    expect(idsOf(result.current.selected)).toEqual([1, 3]);
    // the next page: what is selected on the first one is still selected
    const second = rowsOf(11, 12);
    rerender({ scope: "a", listKey: "2", rows: second });
    expect(idsOf(result.current.selected)).toEqual([1, 3]);
    act(() => result.current.toggle(second[0]));
    expect(idsOf(result.current.selected)).toEqual([1, 3, 11]);
  });

  test("a row is refreshed from the page, so that a report names it as it is", () => {
    const rows = rowsOf(1);
    const { result, rerender } = render({ scope: "a", listKey: "1", rows });
    act(() => result.current.toggle(rows[0]));
    rerender({ scope: "a", listKey: "1", rows: [suggestion({ id: 1, condition: "RIVAL" })] });
    expect(result.current.selected[0].condition).toBe("RIVAL");
  });

  test("a row can be taken out by id, and clearing forgets all", () => {
    const rows = rowsOf(1, 2, 3);
    const { result } = render({ scope: "a", listKey: "1", rows });
    act(() => result.current.set(rows, true));
    act(() => result.current.remove([1, 3, 99]));
    expect(idsOf(result.current.selected)).toEqual([2]);
    act(() => result.current.clear());
    expect(result.current.selected).toEqual([]);
  });

  test("no more than the limit are selected, and the refusal is remembered until the next change", () => {
    const rows = Array.from({ length: DECISION_LIMIT + 3 }, (_, index) => suggestion({ id: index + 1 }));
    const { result } = render({ scope: "a", listKey: "1", rows });
    act(() => result.current.set(rows, true));
    expect(result.current.selected).toHaveLength(DECISION_LIMIT);
    expect(result.current.full).toBe(true);
    expect(result.current.refused).toBe(true);
    act(() => result.current.toggle(rows[0]));
    expect(result.current.selected).toHaveLength(DECISION_LIMIT - 1);
    expect(result.current.refused).toBe(false);
  });
});
