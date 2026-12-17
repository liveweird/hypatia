import { useState } from "react";
import type { Suggestion } from "../api/suggestions";

/** A row and the text it carries: a suggestion the agent corrected is another text, and was not read in the form it has now. */
const keyOf = (row: Pick<Suggestion, "id" | "text">) => `${row.id}\u0000${row.text ?? ""}`;

/**
 * Which cut texts of a list are open, and which have been open at least once, so that a decision can say how many of the rows it
 * takes were never read in full. A row counts as read when its text was open in the list (the reader's own click, or `openAll` for
 * rows that are on the page, which are rendered open straight after): never for a row that is not on the screen.
 */
export function useTextDisclosure() {
  const [state, setState] = useState<{ open: ReadonlySet<string>; seen: ReadonlySet<string> }>({
    open: new Set(),
    seen: new Set(),
  });
  const set = (rows: ReadonlyArray<Pick<Suggestion, "id" | "text">>, on: boolean) =>
    setState((previous) => {
      const open = new Set(previous.open);
      const seen = new Set(previous.seen);
      for (const row of rows) {
        if (on) {
          open.add(keyOf(row));
          seen.add(keyOf(row));
        } else open.delete(keyOf(row));
      }
      return { open, seen };
    });
  return {
    isOpen: (row: Pick<Suggestion, "id" | "text">) => state.open.has(keyOf(row)),
    wasOpened: (row: Pick<Suggestion, "id" | "text">) => state.seen.has(keyOf(row)),
    setOpen: (row: Pick<Suggestion, "id" | "text">, on: boolean) => set([row], on),
    openAll: (rows: ReadonlyArray<Pick<Suggestion, "id" | "text">>) => set(rows, true),
  };
}
