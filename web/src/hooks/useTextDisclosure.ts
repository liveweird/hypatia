import { useState } from "react";
import type { Suggestion } from "../api/suggestions";

type Row = Pick<Suggestion, "id" | "text"> & Partial<Pick<Suggestion, "kind" | "action" | "current">>;

/**
 * A row and the texts it is read by: a suggestion the agent corrected is another text, and was not read in the form it has now. Of
 * a correction of a link the note it replaces is one of them, as is the note a removal of a link or of a reference to Toadie deletes, so
 * a note somebody wrote there since is unread again.
 */
const keyOf = (row: Row) => {
  const loses = row.action === "CHANGE" || (row.action === "REMOVE" && (row.kind === "LINK" || row.kind === "REFERENCE"));
  return `${row.id}\u0000${row.text ?? ""}\u0000${loses ? (row.current?.text ?? "") : ""}`;
};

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
  const set = (rows: ReadonlyArray<Row>, on: boolean) =>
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
    isOpen: (row: Row) => state.open.has(keyOf(row)),
    wasOpened: (row: Row) => state.seen.has(keyOf(row)),
    setOpen: (row: Row, on: boolean) => set([row], on),
    openAll: (rows: ReadonlyArray<Row>) => set(rows, true),
  };
}
