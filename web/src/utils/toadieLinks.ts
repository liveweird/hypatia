// The address of an entity's page in Toadie, built and taken apart. Toadie's two public forms (`web/CLAUDE.md` "Entity page address"
// there, `web/src/utils/entityLinks.ts`) are promises it keeps, so both are spelled out here and nowhere else: the readable
// `/entities/<blueprint>/<identifier>`, and `/entities/view?blueprint=…&identifier=…` for the identities a path cannot carry.
// `entityViewPath` is ported from Toadie with its encoding rules; `parseToadieLink` is its inverse.

const entitiesBasePath = "/entities";
const entityViewBasePath = `${entitiesBasePath}/view`;

/** `encodeURIComponent` plus the five characters it leaves bare (`!'()*`), so a pasted link survives chat clients and Markdown. */
function encodeAddressPart(value: string): string {
  return encodeURIComponent(value).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);
}

/** The identifier as written in the address — a trailing dot is `%2E`, so a dev-server hard reload never reads it as a file extension. */
function encodeIdentifier(value: string): string {
  const encoded = encodeAddressPart(value);
  return encoded.endsWith(".") ? `${encoded.slice(0, -1)}%2E` : encoded;
}

/** Whether a path segment would be re-read by a browser or a proxy (`.`/`..` dot segments, either slash). */
function pathCannotCarry(part: string): boolean {
  return part === "." || part === ".." || part.includes("/") || part.includes("\\");
}

/**
 * The entity's page: `/entities/<blueprint>/<identifier>` (each part encoded), or — when the path form would be ambiguous or
 * unsafe: a part that is a dot segment or holds a slash or backslash, or the identifier `edit` (any case, which Toadie's
 * `:id/edit` route would take) — the query form `/entities/view?blueprint=…&identifier=…`. Never a `%2F` in a path.
 */
export function entityViewPath(blueprint: string, identifier: string): string {
  const b = encodeAddressPart(blueprint);
  const i = encodeIdentifier(identifier);
  if (pathCannotCarry(blueprint) || pathCannotCarry(identifier) || identifier.toLowerCase() === "edit") {
    return `${entityViewBasePath}?blueprint=${b}&identifier=${i}`;
  }
  return `${entitiesBasePath}/${b}/${i}`;
}

/** Where a link to the entity goes: Toadie's address (`GET /api/v1/toadie`, no trailing slash) and the entity's page. */
export function toadieEntityUrl(base: string, blueprint: string, identifier: string): string {
  return `${base}${entityViewPath(blueprint, identifier)}`;
}

/** Why a pasted address is not one of an entity of this Toadie: not an address at all, another site, or not an entity's page. */
export type ToadieLinkProblem = "address" | "site" | "entity";

export type ParsedToadieLink = { ok: true; blueprint: string; identifier: string } | { ok: false; problem: ToadieLinkProblem };

const failure = (problem: ToadieLinkProblem): ParsedToadieLink => ({ ok: false, problem });

/** The two decoded parts of a path form, or null when a part is not valid percent-encoding. */
function decodedParts(parts: string[]): [string, string] | null {
  try {
    return [decodeURIComponent(parts[0]), decodeURIComponent(parts[1])];
  } catch {
    return null;
  }
}

/** The two decoded values of the query form, strictly: a broken percent escape is no value (`URLSearchParams` would let it through), `+` is a space. */
function queryParts(search: string): [string, string] | null {
  let blueprint: string | null = null;
  let identifier: string | null = null;
  try {
    for (const pair of search.replace(/^\?/, "").split("&")) {
      const at = pair.indexOf("=");
      const key = decodeURIComponent((at < 0 ? pair : pair.slice(0, at)).replaceAll("+", " "));
      if (key !== "blueprint" && key !== "identifier") continue;
      const value = decodeURIComponent((at < 0 ? "" : pair.slice(at + 1)).replaceAll("+", " "));
      if (key === "blueprint") blueprint ??= value;
      else identifier ??= value;
    }
  } catch {
    return null;
  }
  return blueprint !== null && identifier !== null ? [blueprint, identifier] : null;
}

/** The blueprint and the identifier of the entity a pasted address names, or why it does not. It has to lie under [base], in either public form. */
export function parseToadieLink(text: string, base: string): ParsedToadieLink {
  let url: URL;
  let root: URL;
  try {
    url = new URL(text.trim());
    root = new URL(base);
  } catch {
    return failure("address");
  }
  if (url.protocol !== "http:" && url.protocol !== "https:") return failure("address");
  let prefix = root.pathname;
  while (prefix.endsWith("/")) prefix = prefix.slice(0, -1);
  const underBase = url.origin === root.origin && (url.pathname === prefix || url.pathname.startsWith(`${prefix}/`));
  if (!underBase) return failure("site");
  let rest = url.pathname.slice(prefix.length);
  if (rest.endsWith("/")) rest = rest.slice(0, -1); // one trailing slash is the same page
  const [, section, ...parts] = rest.split("/");
  if (section !== "entities") return failure("entity");
  let named: [string, string] | null = null;
  if (parts.length === 1 && parts[0] === "view") {
    named = queryParts(url.search);
  } else if (parts.length === 2) {
    named = decodedParts(parts);
    // `/entities/<x>/edit` is the editor of Toadie, never an entity's page (the identifier `edit` has the query form).
    if (named?.[1].toLowerCase() === "edit") named = null;
  }
  if (!named || named[0] === "" || named[1] === "") return failure("entity");
  return { ok: true, blueprint: named[0], identifier: named[1] };
}

/**
 * The blueprint and the identifier of the page `/toadie/<blueprint>/<identifier>`, each percent-decoded exactly ONCE from the address as
 * it was written. React Router decodes a path parameter once more after it has already decoded the path, so for an identifier that
 * holds a literal `%2F` (written `%252F`) its parameter is `/`, a second decoding. A part that is not valid percent-encoding is
 * returned as it is, as the router does. Null when the path is not that of the page.
 */
export function toadieEntityOfPath(pathname: string): { blueprint: string; identifier: string } | null {
  const parts = pathname.split("/");
  if (parts.length === 5 && parts[4] === "") parts.pop(); // one trailing slash is the same page
  if (parts.length !== 4 || parts[0] !== "" || parts[1].toLowerCase() !== "toadie") return null; // the router ignores the case too
  const decode = (part: string) => {
    try {
      return decodeURIComponent(part);
    } catch {
      return part;
    }
  };
  return { blueprint: decode(parts[2]), identifier: decode(parts[3]) };
}
