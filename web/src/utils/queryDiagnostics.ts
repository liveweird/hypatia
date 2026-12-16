// The bridge between a query language's server diagnostics (1-based line/column positions)
// and CodeMirror's `@codemirror/lint` gutter markers (`components/QueryEditor.tsx`).

import type { Diagnostic } from "@codemirror/lint";

/** One diagnostic of a query check: a message, optionally positioned (1-based line/column, the end exclusive) and with a suggested fix. */
export interface QueryDiagnostic {
  message: string;
  line?: number | null;
  column?: number | null;
  endLine?: number | null;
  endColumn?: number | null;
  suggestion?: string | null;
}

/** The 1-based line-start offsets of `doc` (offset 0 for line 1, and so on). */
function lineStartOffsets(doc: string): number[] {
  const offsets = [0];
  for (let i = 0; i < doc.length; i += 1) {
    if (doc[i] === "\n") offsets.push(i + 1);
  }
  return offsets;
}

function offsetOf(doc: string, starts: number[], line: number, column: number): number {
  const lineIndex = Math.min(Math.max(line - 1, 0), starts.length - 1);
  const raw = starts[lineIndex] + Math.max(column - 1, 0);
  return Math.min(Math.max(raw, 0), doc.length);
}

/**
 * Maps the diagnostics' `line`/`column` (1-based) / `endLine`/`endColumn` (exclusive) diagnostics
 * to `@codemirror/lint`'s character-offset `Diagnostic`s against `doc` — the SAME text the
 * diagnostics were computed against (the caller's current draft/query text). A positionless
 * diagnostic (the two evaluation-budget refusals) spans the whole document; a positioned one
 * missing its end spans one character. Every offset is clamped to `doc`'s length, since the
 * checked text and the editor's current text can differ by the time this runs.
 */
export function toLintDiagnostics(diagnostics: QueryDiagnostic[], doc: string): Diagnostic[] {
  const starts = lineStartOffsets(doc);
  return diagnostics.map((diagnostic) => {
    const hasPosition = diagnostic.line != null && diagnostic.column != null;
    const from = hasPosition ? offsetOf(doc, starts, diagnostic.line!, diagnostic.column!) : 0;
    const to =
      hasPosition && diagnostic.endLine != null && diagnostic.endColumn != null
        ? offsetOf(doc, starts, diagnostic.endLine, diagnostic.endColumn)
        : hasPosition
          ? Math.min(from + 1, doc.length)
          : doc.length;
    const message = diagnostic.suggestion
      ? `${diagnostic.message} (Did you mean \`${diagnostic.suggestion}\`?)`
      : diagnostic.message;
    return { from: Math.min(from, to), to: Math.max(from, to), severity: "error", message };
  });
}
