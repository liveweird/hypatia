import {
  ActionIcon,
  Alert,
  Anchor,
  AppShell,
  Autocomplete,
  Badge,
  Chip,
  Fieldset,
  Menu,
  Modal,
  MultiSelect,
  NavLink,
  Select,
  Table,
  TagsInput,
  Tooltip,
  createTheme,
  type MantineColorsTuple,
} from "@mantine/core";
import classes from "./theme.module.css";
import { readableColor } from "./utils/readableColor";
import { foldedOptionsFilter } from "./utils/text";

// "Hypatia" brand palette, Tyrian purple (light → dark, indices 0–9).
const hypatia: MantineColorsTuple = [
  "#fdf0f8",
  "#fadff0",
  "#f4bde0",
  "#eb93cb",
  "#df66b2",
  "#cc3f98",
  "#b32a82",
  "#97206c", // primary (light scheme)
  "#7d1a59", // primary (dark scheme)
  "#5c1242",
];

// Inter is bundled (via @fontsource-variable/inter, imported in main.tsx) so it loads same-origin
// and satisfies the CSP `font-src 'self'`; the system stack is the fallback (e.g. in tests).
const sans =
  "'Inter Variable', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif";

// Design language (the "clean enterprise SaaS" posture shared by the sibling apps): the
// brand colour is the interactive accent — primary CTAs, the active nav item, focus — and
// NOTHING else: links are dark text with a hover underline, chips and badges are light
// tints, icon controls are neutral gray. One colour at one intensity for one job, so the
// few brand-coloured elements on a screen are the ones that matter. The canvas is a quiet near-white
// (dark: dark-8) that lets white surfaces lift on a soft, diffuse shadow scale. Don't
// reintroduce stock-blue actions or stock-green success states.
export const theme = createTheme({
  primaryColor: "hypatia",
  // Shade 7 in light mode — deeper, calmer CTAs than the mid-scale 6.
  primaryShade: { light: 7, dark: 8 },
  // Pick readable text color on filled brand surfaces automatically.
  autoContrast: true,
  defaultRadius: "md",
  colors: { hypatia },
  fontFamily: sans,
  headings: {
    fontFamily: sans,
    fontWeight: "600",
    // Tighter than Mantine's defaults — pages title themselves with order={2}, and the
    // stock 1.625rem reads oversized next to 14-px body text.
    sizes: {
      h1: { fontSize: "1.625rem", lineHeight: "1.3" },
      h2: { fontSize: "1.3rem", lineHeight: "1.35" },
      h3: { fontSize: "1.125rem", lineHeight: "1.4" },
    },
  },
  // Soft, diffuse elevation (the modern-SaaS ambient look) — every `shadow="sm"` Paper picks
  // this up with zero call-site changes.
  shadows: {
    xs: "0 1px 2px rgba(16, 24, 40, 0.04)",
    sm: "0 1px 2px rgba(16, 24, 40, 0.05), 0 1px 3px rgba(16, 24, 40, 0.07)",
    md: "0 4px 8px -2px rgba(16, 24, 40, 0.08), 0 2px 4px -2px rgba(16, 24, 40, 0.06)",
    lg: "0 12px 16px -4px rgba(16, 24, 40, 0.1), 0 4px 6px -2px rgba(16, 24, 40, 0.05)",
    xl: "0 20px 24px -4px rgba(16, 24, 40, 0.1), 0 8px 8px -4px rgba(16, 24, 40, 0.04)",
  },
  components: {
    // Every data table in the app: a card-like frame on the quiet canvas, hoverable rows,
    // and a neutral, compact header row (see theme.module.css). New tables inherit all of it.
    // verticalSpacing xs (10px) + 14px/1.55 text = ~40px rows: the density of a data grid,
    // not a marketing table. Pages never pass a spacing of their own.
    Table: Table.extend({
      defaultProps: { highlightOnHover: true, verticalSpacing: "xs", horizontalSpacing: "md", fz: "sm" },
      classNames: { table: classes.table, thead: classes.tableHead },
    }),
    // The shell surfaces: white header/navbar over a tinted main canvas, crisp separators.
    AppShell: AppShell.extend({
      classNames: {
        main: classes.appMain,
        header: classes.appHeader,
        navbar: classes.appNavbar,
      },
    }),
    NavLink: NavLink.extend({ classNames: { root: classes.navLink, section: classes.navLinkSection } }),
    // Links are text-coloured and underline on hover — the accent is reserved for actions.
    Anchor: Anchor.extend({ defaultProps: { underline: "hover" }, classNames: { root: classes.anchor } }),
    // Filter chips (kinds, relations, categories) are toggles, not calls to action: a
    // light tint when checked, never the filled brand colour.
    Chip: Chip.extend({ defaultProps: { variant: "light" } }),
    // Icon-only controls (row kebabs, edit/delete, tree toggles) are neutral by default;
    // a destructive one passes color="red" explicitly.
    ActionIcon: ActionIcon.extend({ defaultProps: { variant: "subtle", color: "gray" } }),
    Menu: Menu.extend({ defaultProps: { position: "bottom-end", withinPortal: true, shadow: "md" } }),
    // Every searchable Select/MultiSelect/TagsInput matches accent-insensitively ("zolw" finds
    // "Żółw"), mirroring the server-side unaccent list filters. A per-site `filter` prop still
    // wins — don't pass one unless it preserves the diacritics folding (see utils/text.ts).
    Select: Select.extend({ defaultProps: { filter: foldedOptionsFilter } }),
    Autocomplete: Autocomplete.extend({ defaultProps: { filter: foldedOptionsFilter } }),
    MultiSelect: MultiSelect.extend({ defaultProps: { filter: foldedOptionsFilter } }),
    TagsInput: TagsInput.extend({ defaultProps: { filter: foldedOptionsFilter } }),
    Badge: Badge.extend({
      defaultProps: { radius: "sm", variant: "light" },
      classNames: { root: classes.badge, label: classes.badgeLabel },
      vars: (_theme, { color, variant }) => ({
        root: {
          "--badge-color": readableColor(color, variant),
          // Mantine outlines "dark" in a gray that cannot be seen on a dark page.
          "--badge-bd": color === "dark" && variant === "outline" ? "calc(0.0625rem * var(--mantine-scale)) solid currentColor" : undefined,
        },
      }),
    }),
    // Its title and icon; the text of an alert has the colour of all text. Mantine's own variant is "light".
    Alert: Alert.extend({
      vars: (_theme, { color, variant = "light" }) => ({ root: { "--alert-color": readableColor(color, variant) } }),
    }),
    // Form sections (a form's fieldsets): flat, headed by a small caps
    // legend over a hairline — the fieldset/legend semantics stay, the boxes go.
    Fieldset: Fieldset.extend({
      defaultProps: { variant: "unstyled" },
      classNames: { root: classes.formSection, legend: classes.formSectionLegend },
    }),
    Tooltip: Tooltip.extend({ defaultProps: { radius: "md" } }),
    Modal: Modal.extend({ defaultProps: { radius: "md" } }),
  },
});
