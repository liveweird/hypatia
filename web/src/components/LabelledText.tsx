import { type ReactNode } from "react";
import { Group, Text } from "@mantine/core";

/** A small label and a text on one line, the text wrapping beside the label rather than under it. */
export default function LabelledText({ label, children }: { label: string; children: ReactNode }) {
  return (
    <Group gap={4} wrap="nowrap" align="baseline">
      <Text size="xs" c="dimmed" span style={{ flexShrink: 0 }}>
        {label}
      </Text>
      {children}
    </Group>
  );
}
