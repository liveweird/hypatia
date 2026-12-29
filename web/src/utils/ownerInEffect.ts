import type { Asset } from "../api/assets";

// Which of an asset's owners is in effect (`.claude/docs/web/owners.md`). The server's filters and graph judge the same.

type Owned = Pick<Asset, "owner" | "toadieOwner" | "inheritedOwner">;

/** The asset's own, set by hand, else the one Toadie gives it, else the nearest above it. */
export function ownerInEffect({ owner, toadieOwner, inheritedOwner }: Owned): NonNullable<Asset["owner"]> | null {
  return owner ?? toadieOwner?.owner ?? inheritedOwner?.owner ?? null;
}

/** The owner from above where it is the one in effect: the asset has none by hand and Toadie gives it none. */
export function inheritedInEffect({ owner, toadieOwner, inheritedOwner }: Owned): Asset["inheritedOwner"] {
  return owner || toadieOwner ? null : inheritedOwner;
}
