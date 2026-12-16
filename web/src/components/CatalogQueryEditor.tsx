import { type ReactNode, useCallback } from "react";
import { Box, Group, Stack, Text } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { checkQuery, MAX_QUERY_LENGTH } from "../api/queries";
import { useQueryVocabulary } from "../hooks/useQueryVocabulary";
import { queryCompletions } from "../utils/catalogQueryCompletion";
import { catalogQueryStream, queryHighlightStyle } from "../utils/catalogQueryLanguage";
import type { QueryDiagnostic } from "../utils/queryDiagnostics";
import CharCount from "./CharCount";
import QueryEditor from "./QueryEditor";

/**
 * The catalog query editor both query surfaces share: the language, the completion from the
 * server's vocabulary, the debounced live check, and the diagnostics as text under the editor.
 * `refused` are the diagnostics of a run the server refused for exactly this text; they win over the
 * live check, which cannot know a budget refusal. `actions` ride beside the editor.
 */
export default function CatalogQueryEditor({
  value,
  onChange,
  onRun,
  refused,
  actions,
  ariaLabel,
  placeholder,
}: {
  value: string;
  onChange: (value: string) => void;
  onRun: () => void;
  refused?: QueryDiagnostic[];
  actions?: ReactNode;
  ariaLabel: string;
  placeholder?: string;
}) {
  const { t } = useTranslation();
  const vocabulary = useQueryVocabulary().data;
  const completionSource = useCallback(
    (textBeforeCursor: string) => (vocabulary ? queryCompletions(textBeforeCursor, vocabulary) : null),
    [vocabulary],
  );
  const [debounced] = useDebouncedValue(value, 400);
  const tooLong = value.length > MAX_QUERY_LENGTH;
  const check = useQuery({
    queryKey: ["queries", "check", debounced],
    queryFn: () => checkQuery(debounced),
    enabled: debounced.trim() !== "" && debounced.length <= MAX_QUERY_LENGTH,
    staleTime: 60_000,
  });
  const live = debounced === value && !tooLong ? (check.data?.diagnostics ?? null) : null;
  const diagnostics: QueryDiagnostic[] = refused && refused.length > 0 ? refused : (live ?? []);

  return (
    <Stack gap={4}>
      <Group gap="xs" align="flex-start" wrap="nowrap">
        <Box flex={1} miw={0}>
          <QueryEditor
            value={value}
            onChange={onChange}
            onRun={onRun}
            diagnostics={diagnostics}
            language={catalogQueryStream}
            highlightStyle={queryHighlightStyle}
            completionSource={completionSource}
            ariaLabel={ariaLabel}
            placeholder={placeholder}
          />
        </Box>
        {actions}
      </Group>
      {value.length >= MAX_QUERY_LENGTH * 0.8 && <CharCount current={value.length} max={MAX_QUERY_LENGTH} />}
      {diagnostics.length > 0 && (
        <Stack gap={2} role="list" aria-label={t("queries.diagnostics")}>
          {diagnostics.map((diagnostic, index) => (
            // Diagnostics have no identity beyond their order; the list is rebuilt on every check.
            <Text key={index} role="listitem" size="xs" c="red">
              {diagnostic.line != null && diagnostic.column != null && (
                <Text component="span" c="dimmed" mr={4}>
                  {t("queries.position", { line: diagnostic.line, column: diagnostic.column })}
                </Text>
              )}
              {diagnostic.message}
            </Text>
          ))}
        </Stack>
      )}
    </Stack>
  );
}
