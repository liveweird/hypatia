import { createContext } from "react";
import type { LineageSide } from "./lineageGraph";

/** What a box of the lineage canvas can ask for. A context and not node data: React Flow keeps a node by its data. */
export type LineageActions = {
  onSelectTable: (tableId: number) => void;
  onPickColumn: (columnId: number) => void;
  onToggleRows: (tableId: number) => void;
  /** Shows what is hidden on one side of a table, or hides what was shown from it. */
  onToggleSide: (tableId: number, side: LineageSide) => void;
};

export const LineageActionsContext = createContext<LineageActions>({
  onSelectTable: () => {},
  onPickColumn: () => {},
  onToggleRows: () => {},
  onToggleSide: () => {},
});
