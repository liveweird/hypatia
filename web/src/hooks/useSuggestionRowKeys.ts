import { useEffect, useRef, useState, type KeyboardEvent } from "react";
import type { Suggestion } from "../api/suggestions";

/** The keys that decide or change something: they react to a press and never to its repeat. */
const COMMAND_KEYS: ReadonlySet<string> = new Set(["a", "r", "e", "x", " ", "X", "?"]);

export type RowCommand = "approve" | "reject" | "edit" | "help";

/**
 * Roving focus and single-key commands for the rows of the suggestions list. One row is in the tab order; the keys work only while a
 * ROW has the focus: a button, link or checkbox inside it keeps its own keys, an input or a dialog is not in the list at all, and a
 * key with Ctrl, Meta or Alt is the browser's, and a command key does nothing on its auto-repeat (moving may). `j`/`k` and the arrows move, `Home`/`End` go to the ends, `x` or Space ticks the row,
 * `Shift+X` its table, `a`, `r` and `e` approve, reject and edit, `?` asks for the help. When a command removes the row that had the
 * focus, the focus goes to the row below it (or above, for the last one) once the list has moved, if it is nowhere else by then.
 */
export function useSuggestionRowKeys({
  rows,
  tableOf,
  onToggle,
  onToggleTable,
  onCommand,
}: {
  rows: ReadonlyArray<Suggestion>;
  /** The id of the table (or asset) a row is grouped under. */
  tableOf: (row: Suggestion) => number;
  onToggle: (row: Suggestion) => void;
  onToggleTable: (rows: ReadonlyArray<Suggestion>) => void;
  onCommand: (command: RowCommand, row: Suggestion) => void;
}) {
  const [activeId, setActiveId] = useState<number | null>(null);
  const after = useRef<{ gone: number; next: number | undefined } | null>(null);
  const tabId = rows.some((row) => row.id === activeId) ? activeId : rows[0]?.id;

  const rowElement = (id: number) => document.querySelector<HTMLElement>(`tr[data-row-id="${id}"]`);
  const focusId = (id: number | undefined) => {
    if (id === undefined) return;
    setActiveId(id);
    rowElement(id)?.focus();
  };

  useEffect(() => {
    const pending = after.current;
    if (!pending || rows.some((row) => row.id === pending.gone)) return;
    after.current = null;
    const lost = document.activeElement === null || document.activeElement === document.body;
    if (lost && pending.next !== undefined) focusId(pending.next);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- runs when the rows are new; focusId only reads the document
  }, [rows]);

  function onKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (event.defaultPrevented || event.ctrlKey || event.metaKey || event.altKey) return;
    const element = event.target instanceof HTMLElement ? event.target : null;
    if (!element || element !== element.closest("tr[data-row-id]")) return;
    const at = rows.findIndex((candidate) => candidate.id === Number(element.dataset.rowId));
    const row = rows[at];
    if (!row) return;
    // A held key repeats: moving may, a command may not (a held `a` would approve row after row as the list closes up under it).
    if (event.repeat && COMMAND_KEYS.has(event.key)) {
      event.preventDefault();
      return;
    }
    const run = (action: () => void) => {
      event.preventDefault();
      action();
    };
    const leaving = (command: RowCommand) => () => {
      after.current = { gone: row.id, next: rows[at + 1]?.id ?? rows[at - 1]?.id };
      onCommand(command, row);
    };
    if (event.key === "X") return run(() => onToggleTable(rows.filter((other) => tableOf(other) === tableOf(row))));
    if (event.key === "?") return run(() => onCommand("help", row));
    if (event.shiftKey) return;
    switch (event.key) {
      case "j":
      case "ArrowDown":
        return run(() => focusId(rows[Math.min(at + 1, rows.length - 1)]?.id));
      case "k":
      case "ArrowUp":
        return run(() => focusId(rows[Math.max(at - 1, 0)]?.id));
      case "Home":
        return run(() => focusId(rows[0]?.id));
      case "End":
        return run(() => focusId(rows.at(-1)?.id));
      case "x":
      case " ":
        return run(() => onToggle(row));
      case "a":
        return run(leaving("approve"));
      case "r":
        return run(leaving("reject"));
      case "e":
        return run(() => onCommand("edit", row));
    }
  }

  return {
    onKeyDown,
    /** What a row needs to be one stop of the keyboard: in the tab order if it is the active one, and the id the keys find it by. */
    rowProps: (row: Suggestion) => ({
      tabIndex: row.id === tabId ? 0 : -1,
      "data-row-id": row.id,
      onFocus: (event: React.FocusEvent<HTMLElement>) => {
        if (event.target === event.currentTarget) setActiveId(row.id);
      },
    }),
  };
}
