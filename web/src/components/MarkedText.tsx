import { Fragment } from "react";
import { useTranslation } from "react-i18next";
import classes from "../theme.module.css";
import { visibleParts } from "../utils/visibleText";

// After a dot or an underscore a name may break; inside a word it does not.
const BREAK_AFTER = /(?<=[._])/;

/**
 * A text with every character that draws nothing shown as a mark naming its code point (`visibleParts`, which drops the character
 * itself so a bidi control cannot act). With `breaks`, a name may wrap after a dot or an underscore. The mark is CSS content, so
 * copying the text does not copy it.
 */
export default function MarkedText({ text, breaks = false }: { text: string; breaks?: boolean }) {
  const { t } = useTranslation();
  return visibleParts(text).map((part, index) => {
    if (part.kind === "mark") {
      const label = t(`suggestions.invisible.${part.category}`, { code: part.code });
      return <span key={index} role="img" aria-label={label} title={label} data-code={part.code} className={classes.invisibleMark} />;
    }
    if (!breaks) return <Fragment key={index}>{part.text}</Fragment>;
    return (
      <Fragment key={index}>
        {part.text.split(BREAK_AFTER).map((piece, at) => (
          <Fragment key={at}>
            {at > 0 && <wbr />}
            {piece}
          </Fragment>
        ))}
      </Fragment>
    );
  });
}
