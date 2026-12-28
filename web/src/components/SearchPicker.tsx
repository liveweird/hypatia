import { useState, type ReactNode, type Ref } from "react";
import { Alert, Select, Text } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { loadErrorMessage } from "../utils/saveError";

const DEBOUNCE_MS = 300;

/** The picked entry, held by the caller (the form) so its label survives later searches. */
export type PickedOption = { value: string; label: string };

/** What a search answers when it can say that it left matches out (`more`). */
type SearchFound = { options: PickedOption[]; more: boolean };

// A label of one long word wraps inside its option, never past the dropdown.
const OPTION_STYLES = { option: { overflowWrap: "anywhere" } } as const;

/**
 * A searchable, clearable single Select over a server-side name search (debounced), ported from Hammurabi. The caller owns the
 * query and the texts; this owns the search-box mechanics.
 */
export default function SearchPicker({
  label,
  description,
  placeholder,
  clearLabel,
  noMatchLabel,
  queryKey,
  search,
  disabled,
  error,
  picked,
  onPick,
  minTermLength = 0,
  minTermHint,
  exclude,
  maxLength,
  lazy = false,
  moreLabel,
  inputRef,
}: {
  label: string;
  description?: string;
  placeholder: string;
  clearLabel: string;
  /** "No matching …" — states a COMPLETED search for the CURRENT term. */
  noMatchLabel: string;
  /** The query-key prefix; the debounced term is appended. */
  queryKey: readonly unknown[];
  /** Runs the server-side search (page size and sort belong to the caller); `term` is "" for the unfiltered head. */
  search: (term: string) => Promise<PickedOption[] | SearchFound>;
  /** The control is read-only for this session. */
  disabled?: boolean;
  /** A field error (a server conflict the form maps onto this control). */
  error?: ReactNode;
  picked: PickedOption | null;
  onPick: (picked: PickedOption | null) => void;
  /**
   * A server that REQUIRES a search term: the search runs only once the trimmed term has this many characters
   * (code points) and `minTermHint` shows below that, in place of the options and of "No matching …". Default 0: the unfiltered head is searched too.
   */
  minTermLength?: number;
  minTermHint?: string;
  /** Option values left out of the rendered list. Applied at render, never to the cached search, so it cannot go stale. */
  exclude?: ReadonlySet<string>;
  /** The longest term the box accepts (the server's own limit on the search term). */
  maxLength?: number;
  /**
   * Hold the search back until the dropdown is first opened or the user types (a picker that sits on a page for every view of it must
   * not fetch a list nobody asked to see). Default off: the unfiltered head loads with the control.
   */
  lazy?: boolean;
  /** Said below the control, and announced, while the answer to the current term left matches out. */
  moreLabel?: string;
  /** The search box itself, for a caller that moves the keyboard there. */
  inputRef?: Ref<HTMLInputElement>;
}) {
  const { t } = useTranslation();
  const [engaged, setEngaged] = useState(!lazy);
  const [searchValue, setSearchValue] = useState(picked?.label ?? "");
  // The caller may change the pick without a choice here (clearing a row's own owner hands it back the dialog's): the box follows the
  // pick's label, the derived-state pattern (set during render, no effect), else it would show the old label for a value it no longer holds.
  // A new label for the SAME value (its name has arrived) waits while the box holds what the person typed, and Mantine, which writes
  // the pick's label into the box when it changes, is given the old one until then.
  const [held, setHeld] = useState(picked);
  const typing = held !== null && picked?.value === held.value && searchValue !== held.label;
  if (!typing && (picked?.value !== held?.value || picked?.label !== held?.label)) {
    setHeld(picked);
    setSearchValue(picked?.label ?? "");
  }
  const shown = typing ? held : picked;
  // Choosing an option makes Mantine put its label into the search box — that is not a search term.
  const term = shown !== null && searchValue === shown.label ? "" : searchValue.trim();
  const [debounced] = useDebouncedValue(term, DEBOUNCE_MS);
  const settling = term !== debounced;
  const belowMin = codePoints(term) < minTermLength;

  const results = useQuery({
    queryKey: [...queryKey, debounced],
    queryFn: () => search(debounced),
    placeholderData: keepPreviousData,
    enabled: engaged && codePoints(debounced) >= minTermLength,
  });
  const loading = results.isLoading || results.isPlaceholderData;
  // The picked entry leads the options under its own (stable) label: a new term replaces the rows
  // and Mantine drops a value that is no longer in `data`.
  // Below the minimum the previous rows (kept while a new key loads) are not an answer to the shorter term.
  const found = results.data ?? [];
  const answer: SearchFound = Array.isArray(found) ? { options: found, more: false } : found;
  const options = (belowMin ? [] : answer.options).filter((o) => o.value !== shown?.value && !exclude?.has(o.value));
  if (shown !== null) options.unshift(shown);

  // "No matching …" states a COMPLETED search for the CURRENT term; below the minimum the hint takes its place.
  const searchCompleted = !(loading || results.isError || settling);
  const nothingFound = belowMin ? minTermHint : searchCompleted ? noMatchLabel : undefined;

  return (
    <>
      <Select
        label={label}
        // The hint is a standing description (aria-describedby), not only the empty dropdown's message: a screen reader hears the minimum on focus.
        description={[description, minTermHint].filter(Boolean).join(" ") || undefined}
        maxLength={maxLength}
        placeholder={placeholder}
        data={options}
        searchable
        clearable
        // Enter on the focused field must not clear it: the dropdown opens on focus with the held option active.
        allowDeselect={false}
        // A button of the tab order (Mantine's is not). It goes away with the value, so where the keyboard goes is the caller's to say.
        clearButtonProps={{ "aria-label": clearLabel, tabIndex: 0, "aria-hidden": false }}
        searchValue={searchValue}
        onSearchChange={(value) => {
          setSearchValue(value);
          // Mantine puts the pick's label into the box by itself, also on the first render: that is nobody typing.
          if (value !== "" && value !== shown?.label) setEngaged(true);
        }}
        // The server's search says what matches; it may match more than the labels show (a description).
        filter={({ options: found }) => found}
        onDropdownOpen={() => setEngaged(true)}
        value={shown?.value ?? null}
        onChange={(value, option) => onPick(value !== null && option ? { value: option.value, label: option.label } : null)}
        nothingFoundMessage={nothingFound}
        disabled={disabled}
        error={error}
        aria-busy={loading}
        ref={inputRef}
        styles={OPTION_STYLES}
      />
      {/* The region is there before its words are, so that they are announced when they come. */}
      {moreLabel !== undefined && (
        <Text size="xs" c="dimmed" role="status">
          {answer.more && searchCompleted && !belowMin ? moreLabel : null}
        </Text>
      )}
      {results.isError && !belowMin && (
        <Alert color="red" variant="light">
          {loadErrorMessage(results.error, t)}
        </Alert>
      )}
    </>
  );
}

/** The server counts code points, not UTF-16 units — an emoji or an astral letter is one character. */
function codePoints(text: string): number {
  return [...text].length;
}
