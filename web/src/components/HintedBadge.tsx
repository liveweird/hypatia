import { useId } from "react";
import { Badge, Tooltip, VisuallyHidden, type BadgeProps, type MantineColor } from "@mantine/core";
import { BADGE_TEXT } from "../utils/badgeText";

/**
 * A badge that explains itself. The hint is a tooltip for the pointer, a long press and the keyboard focus (the badge takes the
 * focus for that), and the description of the badge for a screen reader: read when the badge is reached, not in the middle of the
 * table on every row.
 *
 * A badge that repeats in every row of a long list would be a tab stop per row. With `tabStop={false}` it takes no focus: the hint
 * stays a tooltip for the pointer and a tap, and is text for a screen reader, which reads it after the badge in the flow of the row.
 */
export default function HintedBadge({
  label,
  hint,
  color,
  variant,
  size,
  tabStop = true,
}: {
  label: string;
  hint: string;
  color: MantineColor;
  variant?: "light" | "outline";
  size?: BadgeProps["size"];
  tabStop?: boolean;
}) {
  const hintId = useId();
  const textColor = variant === "outline" ? undefined : BADGE_TEXT[color];
  if (!tabStop) {
    return (
      <>
        <Tooltip label={hint} multiline maw={300} events={{ hover: true, focus: false, touch: true }}>
          <Badge color={color} variant={variant} size={size} tt="none" c={textColor}>
            {label}
          </Badge>
        </Tooltip>
        <VisuallyHidden>{`(${hint})`}</VisuallyHidden>
      </>
    );
  }
  return (
    <>
      <Tooltip label={hint} multiline maw={300} events={{ hover: true, focus: true, touch: true }}>
        <Badge color={color} variant={variant} size={size} tt="none" tabIndex={0} aria-describedby={hintId} c={textColor}>
          {label}
        </Badge>
      </Tooltip>
      <span id={hintId} hidden>
        {hint}
      </span>
    </>
  );
}
