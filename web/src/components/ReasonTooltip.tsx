import { useId, type ReactElement } from "react";
import { Tooltip } from "@mantine/core";

type OffProps = { "aria-disabled"?: true; "data-disabled"?: true; "aria-describedby"?: string };

/**
 * A button that is off for a reason: it keeps the focus and says why, in a tooltip and as its description (as `GraphOnlyLinked`
 * does). With no reason it is on. The child gets the attributes to spread and still has to ignore the click itself.
 */
export default function ReasonTooltip({ reason, children }: { reason: string | null; children: (off: OffProps) => ReactElement }) {
  const hintId = useId();
  return (
    <>
      <Tooltip label={reason} disabled={reason === null} events={{ hover: true, focus: true, touch: true }}>
        {children(reason === null ? {} : { "aria-disabled": true, "data-disabled": true, "aria-describedby": hintId })}
      </Tooltip>
      {reason !== null && (
        <span id={hintId} hidden>
          {reason}
        </span>
      )}
    </>
  );
}
