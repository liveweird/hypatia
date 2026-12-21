import { describe, expect, it } from "vitest";

// Guards against dead i18n keys: every EN key must be reachable from application source,
// either as a literal string/template segment `t("area.key")` (or the `ParseKeys`-typed
// object literals in utils/navigation.ts etc.) or via an explicitly allowlisted dynamic-key
// prefix (an enum/status-driven `t(\`area.sub.${x}\`)` call this static scan can't otherwise
// resolve). Loads everything through Vite's import.meta.glob — no Node fs/types needed,
// the locales/parity.test.ts idiom for loading JSON, extended to source files via the
// `?raw` query.

type Json = Record<string, unknown>;
type JsonModule = { default: Json };

const EN_MODULES = import.meta.glob<JsonModule>("./en/*.json", { eager: true });
const SOURCE_MODULES = import.meta.glob("../**/*.{ts,tsx}", {
  eager: true,
  query: "?raw",
  import: "default",
}) as Record<string, string>;

// CLDR plural categories: i18next appends `_<category>` at lookup time, so a call site
// passes the BASE key (the key without the plural suffix), never the
// suffixed one — mirrors locales/parity.test.ts's own stripping.
const PLURAL_SUFFIX = /_(zero|one|two|few|many|other)$/;
const pluralBase = (key: string): string => key.replace(PLURAL_SUFFIX, "");

function flatten(obj: unknown, prefix = ""): string[] {
  if (obj !== null && typeof obj === "object") {
    return Object.entries(obj as Json).flatMap(([k, v]) =>
      flatten(v, prefix ? `${prefix}.${k}` : k),
    );
  }
  return [prefix];
}

const ALL_KEYS: string[] = [];
for (const [path, mod] of Object.entries(EN_MODULES)) {
  const match = /^\.\/en\/([^/]+)\.json$/.exec(path);
  if (!match) continue;
  const [, area] = match;
  for (const key of flatten(mod.default)) ALL_KEYS.push(`${area}.${key}`);
}

// Every non-test source file outside locales/ itself, concatenated into one haystack.
// Paths are relative to this file (src/locales/), so "../locales/" is this directory.
const SOURCE_TEXT = Object.entries(SOURCE_MODULES)
  .filter(([path]) => !path.includes(".test.") && !path.startsWith("../locales/"))
  .map(([, text]) => text)
  .join("\n");

function usedLiterally(key: string): boolean {
  return (
    SOURCE_TEXT.includes(`"${key}"`) ||
    SOURCE_TEXT.includes(`'${key}'`) ||
    SOURCE_TEXT.includes(`\`${key}\``)
  );
}

/**
 * Keys reached only through a runtime-built i18n key — one entry per call site, the
 * narrowest prefix that covers it. Add here only after confirming the call site actually
 * interpolates a value into that exact namespace; anything else is dead and should be
 * deleted (EN+PL) instead of allowlisted.
 */
const DYNAMIC_KEY_PREFIXES: ReadonlyArray<string> = [
  // t(`catalog.<vocabulary>.${value}`): the enums of the contract, wherever an asset or a link is shown.
  "catalog.kind.",
  "catalog.engine.",
  "catalog.tableType.",
  "catalog.origin.",
  "catalog.link.",
  "catalog.provenance.",
  "catalog.transformation.",
  // t(`databases.run.${count|row}.${x}`) — components/SyncRunDrawer.tsx (the summary table's axes).
  "databases.run.count.",
  "databases.run.row.",
  // t(`classifications.color.${color}`) — components/ClassificationFormModal.tsx (the ClassificationColor enum).
  "classifications.color.",
  // i18n.t(`queries.example.${key}`) — components/QueryReference.tsx (the ids of the server's example queries).
  "queries.example.",
  // wordOr(i18n, `queries.builder.name.${name}`) — components/GuidedQueryModal.tsx (the property names of the server's vocabulary).
  "queries.builder.name.",
  // t(`common.table.${control}Page`) — components/PaginationBar.tsx (Mantine Pagination's
  // first/previous/next/last control names); listed one by one so the rest of
  // `common.table.*` stays guarded.
  "common.table.firstPage",
  "common.table.previousPage",
  "common.table.nextPage",
  "common.table.lastPage",
  // t(`common.feature.${feature}`) — pages/FeatureFlags.tsx, pages/UserFeatures.tsx
  // (the Feature enum).
  "common.feature.",
  // t(`common.featureHint.${f}`) — pages/UserFeatures.tsx.
  "common.featureHint.",
  // t(`auth.ssoError.${code}`) — pages/Login.tsx (the `#sso_error=` fragment code, narrowed to
  // cancelled | expired | failed | not_allowed).
  "auth.ssoError.",
  // t(`suggestions.<vocabulary>.${value}`) — components/SuggestionStatusCell.tsx, SuggestionConditionBadge.tsx,
  // SuggestionFilterPanel.tsx and SuggestionChange.tsx (the status, kind and condition enums of the contract);
  // `empty.${status}` is the empty state of the status shown (components/SuggestionsTable.tsx); `invisible.${category}` is the
  // mark of a hidden character (components/RawText.tsx).
  "suggestions.status.",
  "suggestions.statusHint.",
  "suggestions.kind.",
  "suggestions.condition.",
  "suggestions.conditionHint.",
  "suggestions.empty.",
  "suggestions.invisible.",
  "suggestions.skip.",
  "suggestions.keys.",
  // t(`suggestions.linkAction.${action}`) — components/SuggestionFilterPanel.tsx, SuggestionDecideAllDialog.tsx (add or remove, the
  // SuggestedLinkAction enum of the contract); t(`graph.suggested.${action}`) — components/GraphSuggestedLinks.tsx.
  "suggestions.linkAction.",
  "graph.suggested.ADD",
  "graph.suggested.REMOVE",
];

function usedDynamically(key: string): boolean {
  return DYNAMIC_KEY_PREFIXES.some((prefix) => key.startsWith(prefix));
}

describe("locale keys are reachable from source (no dead i18n keys)", () => {
  it.each(ALL_KEYS)("%s", (key) => {
    const base = pluralBase(key);
    const reachable =
      usedLiterally(key) || usedLiterally(base) || usedDynamically(key) || usedDynamically(base);
    expect(reachable, `unused key: ${key} — remove it (EN+PL) or allowlist its dynamic prefix`).toBe(
      true,
    );
  });
});
