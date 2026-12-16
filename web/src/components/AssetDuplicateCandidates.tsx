import { Alert, Button, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { createLink, listAssetDuplicateCandidates, type Asset } from "../api/assets";
import { assetPlace } from "../utils/assetPlace";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import AssetName from "./AssetName";
import LoadingBlock from "./LoadingBlock";

/** Columns elsewhere with this column's name and type, each a one-click "Mark as duplicate". */
export default function AssetDuplicateCandidates({ column }: { column: Asset }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const candidates = useQuery({
    queryKey: ["assets", "duplicateCandidates", column.id],
    queryFn: () => listAssetDuplicateCandidates(column.id),
  });
  const mark = useMutation({
    mutationFn: (other: Asset) => createLink({ kind: "DUPLICATES", sourceId: column.id, targetId: other.id }),
    onSuccess: async () => {
      showSuccessToast(t("assets.duplicates.marked"));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });
  const items = candidates.data?.items ?? [];
  if (candidates.isSuccess && items.length === 0) return null;

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Stack gap={2}>
          <Title order={3} size="h4">
            {t("assets.duplicates.candidatesTitle")}
          </Title>
          <Text size="sm" c="dimmed">
            {t("assets.duplicates.candidatesHint")}
          </Text>
        </Stack>
        {candidates.isPending && <LoadingBlock py="sm" />}
        {candidates.isError && (
          <Alert color="red" variant="light" title={t("assets.loadFailed")}>
            {loadErrorMessage(candidates.error, t)}
          </Alert>
        )}
        {mark.isError && (
          <Alert color="red" variant="light" title={t("assets.duplicates.markFailed")}>
            {saveErrorMessage(mark.error, t, {
              conflict: "assets.links.conflict",
              notFound: "assets.links.gone",
              failedStatus: "common.error.actionFailedStatus",
              failed: "common.error.actionFailed",
            })}
          </Alert>
        )}
        {items.map((candidate) => (
          <Group key={candidate.id} justify="space-between" wrap="nowrap" gap="sm">
            <Group gap="sm" wrap="wrap">
              <AssetName asset={candidate} />
              <Text size="sm" c="dimmed">
                {assetPlace(candidate)}
              </Text>
            </Group>
            <Button
              size="xs"
              variant="default"
              onClick={() => mark.mutate(candidate)}
              loading={mark.isPending && mark.variables?.id === candidate.id}
              disabled={mark.isPending}
              aria-label={t("assets.duplicates.markAria", { name: candidate.path })}
            >
              {t("assets.duplicates.mark")}
            </Button>
          </Group>
        ))}
      </Stack>
    </Paper>
  );
}
