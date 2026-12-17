import { useEffect, useRef } from "react";
import { Alert, Anchor, Button, Group, List, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { DecisionReport } from "../hooks/useSuggestionDecisions";
import { changeLabelKey, qualifiedName } from "../utils/suggestionRules";
import MarkedName from "./MarkedName";

/**
 * What a decision did, until it is dismissed: how many were decided, and each one that was left as it was with the reason and a
 * link to its asset. It takes the focus when a decision made from the bar or a button has removed what had it (`focus`).
 */
export default function SuggestionDecisionReport({
  report,
  focus,
  onDismiss,
}: {
  report: DecisionReport;
  focus: boolean;
  onDismiss: () => void;
}) {
  const { t, i18n } = useTranslation();
  const ref = useRef<HTMLDivElement>(null);
  // The focus is taken when a report arrives, and never because `focus` changed afterwards: a later command must not pull it back here.
  useEffect(() => {
    if (focus) ref.current?.focus();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- only a new report takes the focus
  }, [report]);
  const format = (count: number) => count.toLocaleString(i18n.language);
  const { kind, decided, changed, skipped } = report;
  const done =
    decided === 0
      ? t("suggestions.report.nothing")
      : t(kind === "approve" ? "suggestions.report.approved" : "suggestions.report.rejected", { count: decided, formatted: format(decided) });
  return (
    <Alert
      ref={ref}
      tabIndex={-1}
      role="group"
      data-report
      aria-label={t("suggestions.report.region")}
      color={skipped.length === 0 ? "teal" : "orange"}
      variant="light"
      withCloseButton={false}
    >
      <Stack gap="xs">
        <Group justify="space-between" align="flex-start" gap="sm">
          <Text size="sm" fw={500}>
            {done}
            {kind === "approve" && changed > 0 && ` ${t("suggestions.report.changed", { count: changed, formatted: format(changed) })}`}
          </Text>
          <Button size="compact-xs" variant="default" onClick={onDismiss}>
            {t("suggestions.report.dismiss")}
          </Button>
        </Group>
        {skipped.length > 0 && (
          <>
            <Text size="sm">{t("suggestions.report.skipped", { count: skipped.length, formatted: format(skipped.length) })}</Text>
            <List size="sm" spacing={4}>
              {skipped.map(({ row, why }) => (
                <List.Item key={row.id}>
                  <Anchor component={RouterLink} to={`/assets/${row.asset.id}`} size="sm" fw={500}>
                    <MarkedName text={qualifiedName(row)} />
                  </Anchor>
                  {": "}
                  {t(changeLabelKey(row))}
                  {" ("}
                  <MarkedName text={row.client.name} />
                  {"). "}
                  {t(`suggestions.skip.${why}`)}
                </List.Item>
              ))}
            </List>
          </>
        )}
      </Stack>
    </Alert>
  );
}
