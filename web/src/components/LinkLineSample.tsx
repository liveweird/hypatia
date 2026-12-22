import type { LinkKind } from "../api/assets";
import { LINK_STYLE } from "../utils/catalogGraph";

/** A short piece of the line a kind of link is drawn with: its colour, its dash and its arrow. Decoration: the kind is named beside it. */
export default function LinkLineSample({ kind }: { kind: LinkKind }) {
  const look = LINK_STYLE[kind];
  return (
    <svg width={32} height={10} aria-hidden="true" style={{ flexShrink: 0 }}>
      <line x1={0} y1={5} x2={look.arrow ? 26 : 32} y2={5} strokeWidth={1.5} style={{ stroke: look.stroke }} strokeDasharray={look.dash} />
      {look.arrow && <polygon points="24,1 32,5 24,9" style={{ fill: look.stroke }} />}
    </svg>
  );
}
