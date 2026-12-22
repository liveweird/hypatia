import { useId } from "react";
import { Chip, Group, Tooltip } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { LINK_KINDS, type LinkKind } from "../api/assets";
import LinkLineSample from "./LinkLineSample";

/**
 * Which kinds of link the graph draws: a toggle for each. `value` is the view's filter, where the empty list means all, so all
 * three on is handed back as that. The last kind still on stays on (none would be stored as all, the opposite of what was
 * clicked): it keeps the focus and says why, in a tooltip and as its description.
 */
export default function GraphLinkKinds({ value, onChange }: { value: LinkKind[]; onChange: (kinds: LinkKind[]) => void }) {
  const { t } = useTranslation();
  const hintId = useId();
  const shown = value.length === 0 ? LINK_KINDS : LINK_KINDS.filter((kind) => value.includes(kind));
  const toggle = (kind: LinkKind) => {
    const next = LINK_KINDS.filter((other) => shown.includes(other) !== (other === kind));
    if (next.length > 0) onChange(next.length === LINK_KINDS.length ? [] : next);
  };
  return (
    <Group gap={6} role="group" aria-label={t("graph.linkKinds")}>
      {LINK_KINDS.map((kind) => {
        const on = shown.includes(kind);
        const last = on && shown.length === 1;
        return (
          <Tooltip key={kind} label={t("graph.lastLinkKind")} disabled={!last} events={{ hover: true, focus: true, touch: true }}>
            {/* The chip's own events go to its input, which is not seen: the pointer is over what is around it. */}
            <div>
              <Chip
                size="xs"
                checked={on}
                onChange={() => toggle(kind)}
                aria-disabled={last || undefined}
                aria-describedby={last ? hintId : undefined}
                styles={last ? { label: { cursor: "default" } } : undefined}
              >
                <Group component="span" gap={6} wrap="nowrap">
                  <LinkLineSample kind={kind} />
                  {t(`catalog.link.${kind}`)}
                </Group>
              </Chip>
            </div>
          </Tooltip>
        );
      })}
      <span id={hintId} hidden>
        {t("graph.lastLinkKind")}
      </span>
    </Group>
  );
}
