// How an entity of Toadie is named on screen. Its title is another system's text: shown as plain text, never as markup, and in an
// accessible name or a heading without the characters that draw nothing (a bidi control would reorder what stands beside it).

import { withoutHidden } from "./visibleText";

export type NamedEntity = { blueprint: string; identifier: string; title: string | null };

const spoken = (title: string) => withoutHidden(title).replace(/\s+/g, " ").trim();

/** The title worth showing beside the names: null where there is none, nothing of it can be seen, or it only repeats the identifier. */
export function toadieTitle({ title, identifier }: Pick<NamedEntity, "title" | "identifier">): string | null {
  if (title === null) return null;
  const text = spoken(title);
  return text === "" || text.toLowerCase() === identifier.toLowerCase() ? null : title;
}

/** A team by its title, or by its identifier where it has no title or one that nothing of can be seen. */
export function toadieTeamName({ identifier, title }: { identifier: string; title: string | null }): string {
  return title === null || spoken(title) === "" ? identifier : title;
}

/** A team as a sentence holds it: one line of what can be seen of its title, else its identifier. */
export function toadieTeamText({ identifier, title }: { identifier: string; title: string | null }): string {
  const text = title === null ? "" : spoken(title);
  return text === "" ? identifier : text;
}

/** The two values that address an entity, as they read together. */
export function toadieKeys({ blueprint, identifier }: Pick<NamedEntity, "blueprint" | "identifier">): string {
  return `${blueprint} / ${identifier}`;
}

/** The title as a heading or an accessible name holds it: one line of what can be seen. */
export function toadieTitleText(entity: Pick<NamedEntity, "title" | "identifier">): string | null {
  const title = toadieTitle(entity);
  return title === null ? null : spoken(title);
}

/** The whole name of an entity in one line, for an accessible name, a sentence or an option: its title, if any, and its keys. */
export function toadieLabel(entity: NamedEntity): string {
  const title = toadieTitleText(entity);
  return title === null ? toadieKeys(entity) : `${title}, ${toadieKeys(entity)}`;
}
