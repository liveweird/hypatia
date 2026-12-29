import { useLayoutEffect, useRef, type RefObject } from "react";
import { focusIsLost } from "./useFocusAfterRemoval";

// The keyboard on a list whose rows leave as they are answered (the results to check, the owners to decide). A row says which it is
// with `data-row`, and its first link is where the keyboard comes to.

const rowsOf = (list: RefObject<HTMLElement | null>) => [...(list.current?.querySelectorAll<HTMLElement>("[data-row]") ?? [])];

/**
 * Where the keyboard goes as rows leave [list]: it never stays nowhere. From a row that has left it goes to the first row that was
 * after it and is still there, else to the last that was before it (on its link, where a key press decides nothing), and to the list itself when there is no row. Several rows may leave at once, so the order is remembered by the rows'
 * keys and not by places.
 */
export function useRowFocus(list: RefObject<HTMLElement | null>) {
  /** What last had the keyboard in a row, the key of that row and the rows as they were in order. */
  const held = useRef<{ element: Element; key: string; was: ReadonlyArray<string> } | null>(null);
  const order = () => rowsOf(list).map((row) => row.dataset.row!);
  return {
    order,
    onFocus: (event: { target: Element }) => {
      const key = event.target.closest<HTMLElement>("[data-row]")?.dataset.row;
      held.current = key === undefined ? null : { element: event.target, key, was: order() };
    },
    /** To the row [key], or from where it was in the order [was] if it is not there. The rows of [leaving] are about to go. */
    focusFrom: (was: ReadonlyArray<string>, key: string, leaving: ReadonlyArray<string> = []) => {
      const there = new Map(rowsOf(list).filter((row) => !leaving.includes(row.dataset.row!)).map((row) => [row.dataset.row!, row]));
      const at = was.indexOf(key);
      const near = [...was.slice(at), ...was.slice(0, at).reverse()].find((other) => there.has(other));
      const row = near === undefined ? undefined : there.get(near);
      (row?.querySelector<HTMLElement>("a") ?? list.current)?.focus();
    },
    /** The row the keyboard was in, told once when what had it has left the page; until then the order is kept up with the list. */
    takeLeft: () => {
      const last = held.current;
      if (!last) return null;
      if (last.element.isConnected) {
        last.was = order();
        return null;
      }
      held.current = null;
      return last;
    },
  };
}

/** A row may leave with any new answer. Not while [dialogOpen]: the dialog has the keyboard, and whoever closes it says where it goes. */
export function useFocusAfterRowLeft(rows: ReturnType<typeof useRowFocus>, dialogOpen: boolean) {
  useLayoutEffect(() => {
    if (dialogOpen) return;
    const left = rows.takeLeft();
    if (left && focusIsLost()) rows.focusFrom(left.was, left.key);
  });
}
