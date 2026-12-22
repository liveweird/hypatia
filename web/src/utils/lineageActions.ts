import { createContext } from "react";

/** What a box of the lineage canvas can ask for. A context and not node data: React Flow keeps a node by its data. */
export type LineageActions = {
  onSelectTable: (tableId: number) => void;
  onPickColumn: (columnId: number) => void;
  onToggleRows: (tableId: number) => void;
};

export const LineageActionsContext = createContext<LineageActions>({
  onSelectTable: () => {},
  onPickColumn: () => {},
  onToggleRows: () => {},
});
