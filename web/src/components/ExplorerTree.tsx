import { useRef, useState, type KeyboardEvent } from "react";
import { ActionIcon, Anchor, Badge, Button, Group, Text } from "@mantine/core";
import { IconChevronDown, IconChevronRight } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, useNavigate } from "react-router-dom";
import type { Asset } from "../api/assets";
import { EXPLORER_PAGE_SIZE, nodeKey, useExplorerChildren, type ExplorerLevel } from "../hooks/useExplorerChildren";
import { isStringArray, useStoredState } from "../hooks/useStoredState";
import type { TreeRow } from "../utils/treeRows";
import AssetIcon from "./AssetIcon";
import ClassificationBadges from "./ClassificationBadges";
import LoadingBlock from "./LoadingBlock";
import VirtualTreeList, { type MountedRows, type VirtualTreeHandle } from "./VirtualTreeList";

type Node =
  | { id: string; type: "asset"; asset: Asset }
  | { id: string; type: "more"; level: string; remaining: number }
  | { id: string; type: "loading" }
  | { id: string; type: "failed" };

type Row = TreeRow<Node>;

const EXPANDED_KEY = "explorer.expanded";

/**
 * The database > schema > table > column tree. Nothing is fetched until a node is opened; a level longer than one page
 * ends in a "Show more" row. Rows are a flat, windowed list (`VirtualTreeList`) because one schema can hold thousands of
 * tables; the open nodes are remembered per viewer.
 */
export default function ExplorerTree() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [storedExpanded, setStoredExpanded] = useStoredState<string[]>(EXPANDED_KEY, [], isStringArray);
  const expanded = new Set(storedExpanded);
  const [pages, setPages] = useState<Record<string, number>>({});
  const [activeKey, setActiveKey] = useState<string | null>(null);
  const treeRef = useRef<HTMLDivElement>(null);
  const listRef = useRef<VirtualTreeHandle>(null);
  const levels = useExplorerChildren(expanded, pages);

  const rows: Row[] = [];
  const add = (node: Node, path: string, depth: number, hasChildren: boolean, isOpen: boolean) => {
    rows.push({
      item: { node, children: [] },
      path,
      key: `${path}/${node.id}`,
      depth,
      hasChildren,
      collapsed: !isOpen,
    });
  };
  const walk = (levelKey: string, depth: number) => {
    const level: ExplorerLevel | undefined = levels.get(levelKey);
    for (const asset of level?.items ?? []) {
      const key = nodeKey(levelKey, asset.id);
      const open = expanded.has(key);
      add({ id: String(asset.id), type: "asset", asset }, levelKey, depth, asset.childCount > 0, open);
      if (open) walk(key, depth + 1);
    }
    if (level && level.items.length < level.total) {
      add({ id: "more", type: "more", level: levelKey, remaining: level.total - level.items.length }, levelKey, depth, false, false);
    }
    if (level?.loading) add({ id: "loading", type: "loading" }, levelKey, depth, false, false);
    else if (level?.failed) add({ id: "failed", type: "failed" }, levelKey, depth, false, false);
  };
  walk("", 0);

  const toggle = (key: string) =>
    setStoredExpanded(expanded.has(key) ? storedExpanded.filter((k) => k !== key) : [...storedExpanded, key]);
  const showMore = (levelKey: string) => setPages((current) => ({ ...current, [levelKey]: (current[levelKey] ?? 1) + 1 }));
  // The row may be outside the window of mounted rows (Home, End, a long jump): it is scrolled in before it is focused.
  const focusRow = (row: Row | undefined) => {
    if (!row) return;
    setActiveKey(row.key);
    listRef.current?.reveal(rows.indexOf(row), () =>
      treeRef.current?.querySelector<HTMLElement>(`[data-key="${row.key}"]`)?.focus(),
    );
  };

  const isFocusable = (row: Row | undefined) => row?.item.node.type === "asset" || row?.item.node.type === "more";
  const focusable = rows.filter(isFocusable);
  const indexByKey = new Map(rows.map((row, index) => [row.key, index]));
  // The one row in the tab order: the active one, or, when it is not mounted (scrolled away, or none yet), the first
  // mounted row that can take focus, so Tab can always enter the tree.
  const tabKeyIn = ({ first, last }: MountedRows) => {
    const activeIndex = activeKey === null ? undefined : indexByKey.get(activeKey);
    if (activeKey !== null && activeIndex !== undefined && activeIndex >= first && activeIndex <= last && isFocusable(rows[activeIndex])) {
      return activeKey;
    }
    for (let index = first; index <= last; index += 1) if (isFocusable(rows[index])) return rows[index].key;
    return undefined;
  };

  function onKeyDown(event: KeyboardEvent, row: Row) {
    const node = row.item.node;
    const at = focusable.indexOf(row);
    const handled = (action: () => void) => {
      event.preventDefault();
      action();
    };
    switch (event.key) {
      case "ArrowDown":
        return handled(() => focusRow(focusable[at + 1]));
      case "ArrowUp":
        return handled(() => focusRow(focusable[at - 1]));
      case "Home":
        return handled(() => focusRow(focusable[0]));
      case "End":
        return handled(() => focusRow(focusable.at(-1)));
      case "ArrowRight":
        if (node.type === "asset" && row.hasChildren) {
          return handled(() => (row.collapsed ? toggle(row.key) : focusRow(focusable[at + 1])));
        }
        return;
      case "ArrowLeft":
        return handled(() => {
          if (row.hasChildren && !row.collapsed) toggle(row.key);
          else focusRow(focusable.find((candidate) => candidate.key === row.path));
        });
      case "Enter":
        return handled(() => {
          if (node.type === "asset") void navigate(`/assets/${node.asset.id}`);
          else if (node.type === "more") showMore(node.level);
        });
    }
  }

  function renderRow(row: Row, mounted: MountedRows) {
    const node = row.item.node;
    if (node.type === "loading") return <LoadingBlock py="xs" />;
    if (node.type === "failed") {
      return (
        <Text size="sm" c="red" py={4} role="alert">
          {t("assets.explorer.loadFailed")}
        </Text>
      );
    }
    const common = {
      role: "treeitem",
      "aria-level": row.depth + 1,
      "data-key": row.key,
      tabIndex: row.key === tabKeyIn(mounted) ? 0 : -1,
      onFocus: () => setActiveKey(row.key),
      onKeyDown: (event: KeyboardEvent) => onKeyDown(event, row),
      style: { outlineOffset: -2 },
    } as const;
    if (node.type === "more") {
      return (
        <div {...common} aria-selected={false}>
          <Button size="compact-sm" variant="subtle" tabIndex={-1} onClick={() => showMore(node.level)}>
            {t("assets.explorer.showMore", { count: Math.min(node.remaining, EXPLORER_PAGE_SIZE) })}
          </Button>
        </div>
      );
    }
    const { asset } = node;
    const removed = asset.state === "REMOVED";
    return (
      <div {...common} aria-selected={false} aria-expanded={row.hasChildren ? !row.collapsed : undefined}>
        <Group gap={6} wrap="nowrap" py={4}>
          {row.hasChildren ? (
            <ActionIcon
              size="xs"
              tabIndex={-1}
              aria-hidden
              onClick={() => toggle(row.key)}
            >
              {row.collapsed ? <IconChevronRight size={14} /> : <IconChevronDown size={14} />}
            </ActionIcon>
          ) : (
            <span style={{ width: 18, flexShrink: 0 }} />
          )}
          <AssetIcon kind={asset.kind} tableType={asset.tableType} color={removed ? "gray" : undefined} />
          <Anchor component={RouterLink} to={`/assets/${asset.id}`} tabIndex={-1} size="sm" fw={500} c={removed ? "dimmed" : undefined}>
            {asset.name}
          </Anchor>
          {asset.kind === "COLUMN" && asset.dataType && (
            <Text size="xs" c="dimmed" ff="monospace">
              {asset.dataType}
            </Text>
          )}
          {removed && (
            <Badge size="xs" color="gray" variant="light" tt="none">
              {t("catalog.state.REMOVED")}
            </Badge>
          )}
          <ClassificationBadges own={asset.classifications} fromColumns={asset.columnClassifications} tabStops={false} />
          <ChildCount asset={asset} />
        </Group>
      </div>
    );
  }

  return (
    // A tree has rows to walk: while the first level is loading, or when it could not be read, there is none to announce.
    <div {...(focusable.length > 0 ? { role: "tree", "aria-label": t("assets.explorer.title") } : {})} ref={treeRef}>
      <VirtualTreeList ref={listRef} rows={rows} renderRow={renderRow} />
    </div>
  );
}

function ChildCount({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  if (asset.childCount === 0) return null;
  const text =
    asset.kind === "DATABASE"
      ? t("assets.explorer.schemas", { count: asset.childCount })
      : asset.kind === "SCHEMA"
        ? t("assets.explorer.tables", { count: asset.childCount })
        : t("assets.explorer.columns", { count: asset.childCount });
  return (
    <Text size="xs" c="dimmed">
      {text}
    </Text>
  );
}
