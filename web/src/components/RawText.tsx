import { useId, useState } from "react";
import { Anchor, Text, type TextProps } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { clampText } from "../utils/visibleText";
import MarkedText from "./MarkedText";

const MAX_CHARS = 280;
const MAX_LINES = 5;

// What the toggle adds is not part of the text: it must not be copied with it.
const NOT_COPIED = { userSelect: "none" } as const;

/**
 * Text exactly as it is, for a person who has to decide on it: no Markdown (a link definition renders to nothing), line breaks
 * kept, and every character that draws nothing shown as a mark with its code point. A long text is cut and says how much more
 * there is; one button, which keeps its place and the focus, opens it in place and closes it again.
 */
export default function RawText({ text, ...props }: { text: string } & Omit<TextProps, "children">) {
  const { t, i18n } = useTranslation();
  const [open, setOpen] = useState(false);
  const id = useId();
  const { shown, hidden } = clampText(text, MAX_CHARS, MAX_LINES);
  return (
    <Text
      size="sm"
      component="div"
      style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere", unicodeBidi: "isolate" }}
      {...props}
    >
      <span id={id}>
        <MarkedText text={open ? text : shown} />
      </span>
      {hidden > 0 && (
        <>
          <span style={NOT_COPIED}>{open ? " " : "… "}</span>
          <Anchor
            component="button"
            type="button"
            size="xs"
            fw={600}
            style={NOT_COPIED}
            aria-expanded={open}
            aria-controls={id}
            onClick={() => setOpen(!open)}
          >
            {open ? t("suggestions.text.showLess") : t("suggestions.text.showAll", { count: hidden, formatted: hidden.toLocaleString(i18n.language) })}
          </Anchor>
        </>
      )}
    </Text>
  );
}
