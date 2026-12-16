import { useImperativeHandle, useLayoutEffect, useRef, type CSSProperties, type ReactNode, type Ref } from "react";
import { useVirtualRows } from "../hooks/useVirtualRows";
import type { TreeRow } from "../utils/treeRows";
import classes from "../theme.module.css";

/** The first and last row index that are mounted (`last` is -1 for an empty list). */
export type MountedRows = { first: number; last: number };

/** What a page can ask of the tree: [reveal] calls [then] as soon as the row at [index] is mounted. */
export type VirtualTreeHandle = { reveal: (index: number, then: () => void) => void };

/**
 * A hierarchy page's tree body: a flat list of [rows] (see `utils/treeRows.ts`), each
 * wrapped in a line that carries its indentation and branch guides from its depth. Past the
 * virtualization threshold only the rows in view are mounted — positioned absolutely inside a
 * box as tall as the whole list, with measured heights — otherwise every row simply flows.
 * The row content itself is the page's: [renderRow] keeps each page's own controls and labels, and is told which rows
 * are mounted right now, because a roving tab stop on a row that is not mounted would leave the list out of the tab order.
 * A row that is not mounted cannot be focused: [VirtualTreeHandle.reveal] brings it into the window first.
 */
export default function VirtualTreeList<N extends { id: string }>({
  rows,
  renderRow,
  ref,
}: {
  rows: TreeRow<N>[];
  renderRow: (row: TreeRow<N>, mounted: MountedRows) => ReactNode;
  ref?: Ref<VirtualTreeHandle>;
}) {
  const { attachList, measureRow, enabled, items, totalSize, scrollToIndex } = useVirtualRows(
    rows.length,
    (index) => rows[index]?.key ?? `#${index}`,
  );
  const mounted: MountedRows = { first: items[0]?.index ?? 0, last: items.at(-1)?.index ?? -1 };
  const current = useRef(mounted);
  const pending = useRef<{ index: number; then: () => void } | null>(null);
  const isMounted = (index: number) => index >= current.current.first && index <= current.current.last;

  useImperativeHandle(ref, () => ({
    reveal(index, then) {
      if (isMounted(index)) {
        then();
        return;
      }
      pending.current = { index, then };
      scrollToIndex(index);
    },
  }));
  // After every render the window is known; a row that was asked for and has just been mounted is handed over.
  useLayoutEffect(() => {
    current.current = mounted;
    const waiting = pending.current;
    if (waiting && isMounted(waiting.index)) {
      pending.current = null;
      waiting.then();
    }
  });

  return (
    <div
      ref={attachList}
      className={enabled ? classes.virtualList : undefined}
      style={enabled ? { height: totalSize } : undefined}
    >
      {items.map(({ index, offset }) => {
        const row = rows[index];
        const style = { "--tree-depth": row.depth } as CSSProperties;
        if (enabled) style.transform = `translateY(${offset}px)`;
        return (
          <div
            key={row.key}
            ref={measureRow}
            data-index={enabled ? index : undefined}
            className={enabled ? `${classes.treeLine} ${classes.virtualRow}` : classes.treeLine}
            style={style}
          >
            {renderRow(row, mounted)}
          </div>
        );
      })}
    </div>
  );
}
