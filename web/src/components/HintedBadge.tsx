import { useId } from "react";
import { Badge, Tooltip, type MantineColor } from "@mantine/core";
import { BADGE_TEXT } from "../utils/badgeText";

/**
 * A badge that explains itself. The hint is a tooltip for the pointer, a long press and the keyboard focus (the badge takes the
 * focus for that), and the description of the badge for a screen reader: read when the badge is reached, not in the middle of the
 * table on every row.
 */
export default function HintedBadge({
  label,
  hint,
  color,
  variant,
}: {
  label: string;
  hint: string;
  color: MantineColor;
  variant?: "light" | "outline";
}) {
  const hintId = useId();
  return (
    <>
      <Tooltip label={hint} multiline maw={300} events={{ hover: true, focus: true, touch: true }}>
        <Badge color={color} variant={variant} tt="none" tabIndex={0} aria-describedby={hintId} c={variant === "outline" ? undefined : BADGE_TEXT[color]}>
          {label}
        </Badge>
      </Tooltip>
      <span id={hintId} hidden>
        {hint}
      </span>
    </>
  );
}
