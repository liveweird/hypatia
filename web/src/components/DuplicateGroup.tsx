import { useState } from "react";
import { Alert, Badge, Button, Checkbox, Group, Paper, Stack, Text } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { createLink, type DuplicateCandidatePage } from "../api/assets";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import AssetName from "./AssetName";

type Group_ = DuplicateCandidatePage["items"][number];

/**
 * One set of columns that share a name and a type. Two columns are marked with one click; in a larger set the person
 * ticks the two that are really the same data. The set stays until every column is linked, so the linked ones say so.
 */
export default function DuplicateGroup({ group }: { group: Group_ }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [chosen, setChosen] = useState<number[]>([]);
  const pair = group.columns.length === 2 ? group.columns.map((column) => column.id) : chosen;

  const mark = useMutation({
    mutationFn: ([sourceId, targetId]: number[]) => createLink({ kind: "DUPLICATES", sourceId, targetId }),
    onSuccess: async () => {
      showSuccessToast(t("assets.duplicates.marked"));
      setChosen([]);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });

  function toggle(id: number, on: boolean) {
    setChosen((current) => (on ? [...current, id] : current.filter((other) => other !== id)));
  }
  const choosing = group.columns.length > 2;

  return (
    <Paper withBorder radius="md" p="md" component="section" aria-label={`${group.name} ${group.dataType}`}>
      <Stack gap="sm">
        <Group justify="space-between" gap="sm">
          <Group gap="sm">
            <Text fw={600}>{group.name}</Text>
            <Text size="sm" ff="monospace" c="dimmed">
              {group.dataType}
            </Text>
            <Badge size="sm" variant="light" color="gray" tt="none">
              {t("assets.duplicates.columnCount", { count: group.count })}
            </Badge>
          </Group>
          <Button
            size="xs"
            onClick={() => mark.mutate(pair)}
            disabled={pair.length !== 2}
            loading={mark.isPending}
          >
            {choosing ? t("assets.duplicates.markChosen") : t("assets.duplicates.markPair")}
          </Button>
        </Group>
        {choosing && (
          <Text size="xs" c="dimmed">
            {t("assets.duplicates.chooseTwo", { count: chosen.length })}
          </Text>
        )}
        {mark.isError && (
          <Alert color="red" variant="light" title={t("assets.duplicates.markFailed")}>
            {saveErrorMessage(mark.error, t, {
              conflict: "assets.links.conflict",
              notFound: "assets.links.gone",
              invalid: "assets.links.invalid",
              failedStatus: "common.error.actionFailedStatus",
              failed: "common.error.actionFailed",
            })}
          </Alert>
        )}
        <Stack gap={4}>
          {group.columns.map((column) => (
            <Group key={column.id} gap="sm" wrap="nowrap">
              {choosing && (
                <Checkbox
                  aria-label={t("assets.duplicates.chooseAria", { name: column.path })}
                  checked={chosen.includes(column.id)}
                  disabled={!chosen.includes(column.id) && chosen.length >= 2}
                  onChange={(event) => toggle(column.id, event.currentTarget.checked)}
                />
              )}
              <AssetName asset={column} />
              <Text size="sm" c="dimmed" style={{ overflowWrap: "anywhere" }}>
                {column.path}
              </Text>
              {group.linkedIds.includes(column.id) && (
                <Badge size="sm" variant="light" tt="none" style={{ flexShrink: 0 }}>
                  {t("assets.duplicates.linked")}
                </Badge>
              )}
            </Group>
          ))}
        </Stack>
        {group.count > group.columns.length && (
          <Text size="xs" c="dimmed">
            {t("assets.duplicates.firstOnly", {
              shown: group.columns.length,
              total: group.count.toLocaleString(i18n.language),
            })}
          </Text>
        )}
      </Stack>
    </Paper>
  );
}
