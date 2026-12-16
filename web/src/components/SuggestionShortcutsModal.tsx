import { Kbd, Modal, Stack, Table, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import DataTable from "./DataTable";

const SHORTCUTS: ReadonlyArray<{ keys: string[]; what: "next" | "previous" | "first" | "last" | "select" | "group" | "approve" | "reject" | "edit" | "help" }> = [
  { keys: ["j", "↓"], what: "next" },
  { keys: ["k", "↑"], what: "previous" },
  { keys: ["Home"], what: "first" },
  { keys: ["End"], what: "last" },
  { keys: ["x", "Space"], what: "select" },
  { keys: ["Shift+X"], what: "group" },
  { keys: ["a"], what: "approve" },
  { keys: ["r"], what: "reject" },
  { keys: ["e"], what: "edit" },
  { keys: ["?"], what: "help" },
];

/** The keys of the list, for a person who asked ("?"). They work while a row has the focus, and nowhere else. */
export default function SuggestionShortcutsModal({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation();
  return (
    <Modal opened onClose={onClose} title={t("suggestions.keys.title")} centered>
      <Stack gap="sm">
        <Text size="sm">{t("suggestions.keys.where")}</Text>
        <DataTable label={t("suggestions.keys.title")}>
          <Table.Tbody>
            {SHORTCUTS.map(({ keys, what }) => (
              <Table.Tr key={keys.join()}>
                <Table.Td w={140}>
                  {keys.map((key, index) => (
                    <span key={key}>
                      {index > 0 && " "}
                      <Kbd>{key}</Kbd>
                    </span>
                  ))}
                </Table.Td>
                <Table.Td>{t(`suggestions.keys.${what}`)}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </DataTable>
        <Text size="sm" c="dimmed">
          {t("suggestions.keys.note")}
        </Text>
      </Stack>
    </Modal>
  );
}
