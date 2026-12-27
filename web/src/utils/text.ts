import type { ComboboxItem, OptionsFilter } from "@mantine/core";

// NFD decomposition misses letters that have no combining mark: ł/Ł is L-with-stroke, so it
// survives the \p{M} strip and needs an explicit mapping (same for đ, ø and the ligatures).
// Lowercase-only keys — folding lowercases first. Mirrors the server's unaccent() rules
// (infra/db/Sql.kt containsNormalized) closely enough for the option labels shown here.
const NON_DECOMPOSING: Record<string, string> = {
  ł: "l",
  đ: "d",
  ø: "o",
  æ: "ae",
  œ: "oe",
  ß: "ss",
};

/** Case- and accent-insensitive fold: "Żółw" → "zolw". */
export function foldDiacritics(s: string): string {
  return s
    .toLowerCase()
    .normalize("NFD")
    .replace(/\p{M}+/gu, "")
    .replace(/[łđøæœß]/g, (c) => NON_DECOMPOSING[c]);
}

const matches = (item: ComboboxItem, query: string) => foldDiacritics(item.label).includes(query);

// Drop-in replacement for Mantine's defaultOptionsFilter — the same label-contains-search
// contract (grouped options included), but diacritics-insensitive on both sides so typing
// "zolw" finds "Żółw". Wired app-wide as the Select/MultiSelect/TagsInput default in theme.ts.
// Like Mantine's it gives at most `limit` options, counted over all groups (no limit is Infinity).
export const foldedOptionsFilter: OptionsFilter = ({ options, search, limit }) => {
  const query = foldDiacritics(search.trim());
  let room = limit;
  const take = (items: ComboboxItem[]) => {
    const found = items.filter((item) => matches(item, query)).slice(0, room);
    room -= found.length;
    return found;
  };
  return options.flatMap<ReturnType<OptionsFilter>[number]>((option) => {
    if (!("group" in option)) return take([option]);
    const items = take(option.items);
    return items.length > 0 ? [{ ...option, items }] : [];
  });
};
