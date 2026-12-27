// The rows of the list of paths, from an answer of `GET /api/v1/lineage/paths`: what every id of a path names, the facts of its
// steps and what they add up to. Pure.

import type { ClassificationRef, Link, LinkTransformation } from "../api/assets";
import type { LineageColumn, LineagePath, LineagePaths, LineagePathStep, LineageTable } from "../api/lineage";
import { placeOf } from "./lineageGraph";

/** What one id of a path names: a table, or a column with its table. */
export type PathEnd = { id: number; table: LineageTable; column: LineageColumn | null };

export type PathStepRow = {
  from: PathEnd;
  to: PathEnd;
  facts: LineagePathStep;
  /** The classifications this step is to check for, in the order of the registry. */
  toCheck: ClassificationRef[];
};

export type PathRow = {
  key: string;
  path: LineagePath;
  nodes: PathEnd[];
  steps: PathStepRow[];
  /** What the links of the whole path say happens to the data, in the order met, each once. */
  transformations: LinkTransformation[];
  /** A link somewhere on the path does not say. */
  unstated: boolean;
  /** The databases the path goes through, in the order met: one that the path comes back to is named again. */
  databases: string[];
  /** What lies between the ends: each by its name, or by its whole path where another node of the answer has that name too. */
  through: string[];
  /** The classifications some step of the path is to check for, in the order of the registry. */
  toCheck: ClassificationRef[];
};

/** `table`, or `table.column`. */
export const endName = (end: PathEnd) => (end.column ? `${end.table.name}.${end.column.name}` : end.table.name);

/** `database.schema.table`, or `database.schema.table.column`: for sentences and accessible names. */
export const endPath = (end: PathEnd) => `${placeOf(end.table)}.${endName(end)}`;

function endsOf(answer: LineagePaths): Map<number, PathEnd> {
  return new Map(
    answer.tables.flatMap((table): Array<[number, PathEnd]> => [
      [table.id, { id: table.id, table, column: null }],
      ...table.columns.map((column): [number, PathEnd] => [column.id, { id: column.id, table, column }]),
    ]),
  );
}

/** The table or column an id of the answer names. */
export const endOf = (answer: LineagePaths, id: number): PathEnd | undefined => endsOf(answer).get(id);

/** Every table and column of an answer, by its id, as sentences name it. */
export const endPaths = (answer: LineagePaths): Array<[number, string]> => [...endsOf(answer).values()].map((end) => [end.id, endPath(end)]);

/**
 * The links with a note among [links] that are behind [step]: what is derived from what, both ends still there, between the two
 * nodes of the step (at the level of tables, between any of their columns or the tables themselves). A link is stored against the
 * flow: its `source` is the result and its `target` is where the data comes from.
 */
export function stepNotes(links: readonly Link[], step: { from: { id: number }; to: { id: number } }, tables: boolean): Array<Link & { note: string }> {
  const node = (end: Link["source"]) => (tables ? (end.tableId ?? end.id) : end.id);
  return links.filter(
    (link): link is Link & { note: string } =>
      link.kind === "DERIVED_FROM" &&
      link.source.state === "ACTIVE" &&
      link.target.state === "ACTIVE" &&
      node(link.source) === step.to.id &&
      node(link.target) === step.from.id &&
      !!link.note?.trim(),
  );
}

/** The names that more than one node of the answer's paths goes by (a table of one name in two schemas or databases). */
function sharedNames(answer: LineagePaths, ends: ReadonlyMap<number, PathEnd>): ReadonlySet<string> {
  const seen = new Set<string>();
  const shared = new Set<string>();
  for (const id of new Set(answer.paths.flatMap((path) => path.nodeIds))) {
    const end = ends.get(id);
    if (!end) continue;
    const name = endName(end);
    if (seen.has(name)) shared.add(name);
    seen.add(name);
  }
  return shared;
}

/** The classifications of these ids as the answer names them, in its order, which is the registry's. */
const namedIn = (answer: LineagePaths, ids: ReadonlySet<number>) => answer.classifications.filter((entry) => ids.has(entry.id));

/** Only the rows that have something to check. Of the rows given: what an answer does not list was not judged. */
export const withSomethingToCheck = (rows: readonly PathRow[]): PathRow[] => rows.filter((row) => row.toCheck.length > 0);

export function toPathRows(answer: LineagePaths): PathRow[] {
  const ends = endsOf(answer);
  const facts = new Map(answer.steps.map((step) => [`${step.fromId}>${step.toId}`, step]));
  const shared = sharedNames(answer, ends);
  return answer.paths.flatMap((path) => {
    const nodes = path.nodeIds.flatMap((id) => ends.get(id) ?? []);
    const steps = nodes.slice(1).flatMap((to, index) => {
      const from = nodes[index];
      const step = facts.get(`${from.id}>${to.id}`);
      return step ? [{ from, to, facts: step, toCheck: namedIn(answer, new Set(step.toCheck)) }] : [];
    });
    // The contract names every node and every step of a path; one that is not all there is not shown as if it were.
    if (nodes.length !== path.nodeIds.length || steps.length !== nodes.length - 1) return [];
    const databases = nodes.filter((node, index) => index === 0 || node.table.databaseId !== nodes[index - 1].table.databaseId);
    return [
      {
        key: path.nodeIds.join(">"),
        path,
        nodes,
        steps,
        transformations: [...new Set(steps.flatMap((step) => step.facts.transformations))],
        unstated: steps.some((step) => step.facts.unstated),
        databases: databases.map((node) => node.table.databaseName),
        through: nodes.slice(1, -1).map((node) => (shared.has(endName(node)) ? endPath(node) : endName(node))),
        toCheck: namedIn(answer, new Set(steps.flatMap((step) => step.facts.toCheck))),
      },
    ];
  });
}
