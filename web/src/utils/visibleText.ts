// An agent's text is shown to a person who decides on it, so nothing in it may stay hidden: a character that draws nothing (a
// zero-width joiner, a bidi control, any control or format character) is replaced by a visible mark, and a long text is cut
// only where the reader is told there is more.

type MarkCategory = "control" | "format" | "separator" | "filler";

export type TextPart = { kind: "text"; text: string } | { kind: "mark"; code: string; category: MarkCategory };

// Blank characters that are neither control nor format characters: combining grapheme joiner, Hangul and Khmer fillers, braille blank.
const FILLERS = new Set([0x034f, 0x115f, 0x1160, 0x17b4, 0x17b5, 0x2800, 0x3164, 0xffa0]);

// What is shown as it is: the line break and the tab give the text its layout, and a carriage return that ends a Windows line.
function categoryOf(char: string, next: string | undefined): MarkCategory | null {
  if (char === "\n" || char === "\t" || (char === "\r" && next === "\n")) return null;
  if (/\p{Cc}/u.test(char)) return "control";
  if (/\p{Cf}/u.test(char)) return "format";
  if (/[\p{Zl}\p{Zp}]/u.test(char)) return "separator";
  return FILLERS.has(char.codePointAt(0) ?? 0) ? "filler" : null;
}

const codeOf = (char: string) => `U+${(char.codePointAt(0) ?? 0).toString(16).toUpperCase().padStart(4, "0")}`;

/** The text in runs of visible characters, with every hiding character as its own mark (the character itself is dropped, so it cannot act). */
export function visibleParts(text: string): TextPart[] {
  const chars = Array.from(text);
  const parts: TextPart[] = [];
  let run = "";
  chars.forEach((char, index) => {
    const category = categoryOf(char, chars[index + 1]);
    if (category === null) {
      run += char;
      return;
    }
    if (run) parts.push({ kind: "text", text: run });
    run = "";
    parts.push({ kind: "mark", code: codeOf(char), category });
  });
  if (run) parts.push({ kind: "text", text: run });
  return parts;
}

/** The first characters or lines of a text, and how many characters (code points) are left out. Nothing is left out of a short text. */
export function clampText(text: string, maxChars: number, maxLines: number): { shown: string; hidden: number } {
  const chars = Array.from(text);
  let cut = Math.min(chars.length, maxChars);
  let lines = 1;
  for (let i = 0; i < cut; i++) {
    if (chars[i] === "\n" && ++lines > maxLines) {
      cut = i;
      break;
    }
  }
  return { shown: chars.slice(0, cut).join(""), hidden: chars.length - cut };
}
