import type { ParseKeys } from "i18next";
import {
  IconAlertTriangle,
  IconArrowsSplit2,
  IconBinaryTree,
  IconChecklist,
  IconColumns3,
  IconCopy,
  IconDatabase,
  IconHistory,
  IconKey,
  IconLayoutDashboard,
  IconSchema,
  IconSettings,
  IconTable,
  IconTags,
  IconTerminal2,
  IconToggleLeft,
  IconUserQuestion,
  IconUsers,
  IconUsersGroup,
  type Icon,
} from "@tabler/icons-react";

export type NavLeaf = {
  to: string;
  /** An i18n key, resolved with t() at render time. */
  label: ParseKeys;
  icon: Icon;
  /** When set, the leaf renders only for ADMIN sessions. */
  adminOnly?: boolean;
  /** When set, the leaf renders only where the server reads Toadie: nothing else fills its page. */
  toadieOnly?: boolean;
  /** A count the sidebar shows beside the label while it is above zero. */
  badge?: "pendingSuggestions" | "openOwnerQuestions";
};

/** A labelled, always-open block of leaves — a section, never a collapsible group. */
export type NavSection = {
  label: ParseKeys;
  items: ReadonlyArray<NavLeaf>;
};

/**
 * The navigation model, shared by the sidebar and the command palette. Sections are labelled,
 * always-open blocks: every leaf is always in the DOM, so tests and deep links address the links
 * directly, and a static label costs less vertical space than a toggle. A new area of the app
 * adds one more section here (the sidebar and the palette pick it up); an admin-only leaf is
 * filtered per session and an empty section disappears with its leaves.
 */
const NAV_SECTIONS: ReadonlyArray<NavSection> = [
  {
    label: "appShell.section.catalog",
    items: [
      { to: "/", label: "appShell.nav.overview", icon: IconLayoutDashboard },
      { to: "/databases", label: "appShell.nav.databases", icon: IconDatabase },
      { to: "/explorer", label: "appShell.nav.explorer", icon: IconBinaryTree },
      { to: "/tables", label: "appShell.nav.tables", icon: IconTable },
      { to: "/columns", label: "appShell.nav.columns", icon: IconColumns3 },
      { to: "/graph", label: "appShell.nav.graph", icon: IconSchema },
      { to: "/lineage", label: "appShell.nav.lineage", icon: IconArrowsSplit2 },
      { to: "/results-to-check", label: "appShell.nav.checks", icon: IconAlertTriangle },
      { to: "/owner-questions", label: "appShell.nav.ownerQuestions", icon: IconUserQuestion, toadieOnly: true, badge: "openOwnerQuestions" },
      { to: "/query", label: "appShell.nav.query", icon: IconTerminal2 },
      { to: "/duplicates", label: "appShell.nav.duplicates", icon: IconCopy },
      { to: "/suggestions", label: "appShell.nav.suggestions", icon: IconChecklist, badge: "pendingSuggestions" },
    ],
  },
  {
    label: "appShell.section.administration",
    items: [
      { to: "/classifications", label: "appShell.nav.classifications", icon: IconTags, adminOnly: true },
      { to: "/owners", label: "appShell.nav.owners", icon: IconUsersGroup, adminOnly: true },
      { to: "/users", label: "appShell.nav.users", icon: IconUsers, adminOnly: true },
      { to: "/feature-flags", label: "appShell.nav.featureFlags", icon: IconToggleLeft, adminOnly: true },
      { to: "/integration-clients", label: "appShell.nav.integrationClients", icon: IconKey, adminOnly: true },
      { to: "/settings", label: "appShell.nav.settings", icon: IconSettings, adminOnly: true },
    ],
  },
];

/** Account-scoped leaves: the header user menu and the palette render them, the sidebar never. */
export const ACCOUNT_NAV: ReadonlyArray<NavLeaf> = [
  { to: "/change-password", label: "appShell.nav.changePassword", icon: IconKey },
  { to: "/changelog", label: "appShell.nav.changelog", icon: IconHistory },
];

/** The sections a session sees: admin-only and Toadie-only leaves filtered, empty sections dropped. */
export function sectionsFor(admin: boolean, toadieRead = false): NavSection[] {
  return NAV_SECTIONS.flatMap((section) => {
    const items = section.items.filter((leaf) => (!leaf.adminOnly || admin) && (!leaf.toadieOnly || toadieRead));
    return items.length > 0 ? [{ ...section, items }] : [];
  });
}

/** Longest-matching-prefix active-link resolution over `leaves` (a leaf matches the exact path
 *  or a sub-path of it, so `/user` never matches `/users`). */
export function activeNavPath(pathname: string, leaves: ReadonlyArray<NavLeaf>): string | null {
  const matches = (to: string) => pathname === to || (to !== "/" && pathname.startsWith(`${to}/`));
  return (
    leaves
      .map((leaf) => leaf.to)
      .filter(matches)
      .sort((a, b) => b.length - a.length)[0] ?? null
  );
}
