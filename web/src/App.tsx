/* eslint-disable react-refresh/only-export-components -- the route tree lives beside the shell it mounts, and tests build a router from it */
import { lazy, Suspense, useState } from "react";
import { Anchor, AppShell, Badge, Box, Burger, Group, NavLink, ScrollArea, Text } from "@mantine/core";
import { useDisclosure } from "@mantine/hooks";
import {
  createBrowserRouter,
  createRoutesFromElements,
  Link as RouterLink,
  Outlet,
  Route,
  RouterProvider,
  useLocation,
} from "react-router-dom";
import { useTranslation } from "react-i18next";
import { isAdmin } from "./api/session";
import { RedirectIfAuthed, RequireAuth } from "./auth";
import BrandLogo from "./components/BrandLogo";
import CommandPalette from "./components/CommandPalette";
import LoadingBlock from "./components/LoadingBlock";
import TelemetryPanelCrash from "./components/TelemetryPanelCrash";
import UserMenu from "./components/UserMenu";
import VersionStamp from "./components/VersionStamp";
import ErrorBoundary, { RouteErrorBoundary } from "./components/ErrorBoundary";
import { useOpenOwnerQuestionCount } from "./hooks/useOpenOwnerQuestionCount";
import { setTelemetryPanelOpen, useTelemetryPanelOpen } from "./hooks/useTelemetryPanel";
import { usePendingSuggestionCount } from "./hooks/usePendingSuggestionCount";
import { useToadieRead } from "./hooks/useToadieReading";
import { activeNavPath, sectionsFor, type NavLeaf } from "./utils/navigation";
import classes from "./theme.module.css";

// The ADMIN telemetry panel: a lazy chunk (with the charts) a non-admin never downloads; it is only mounted for an ADMIN with the panel open.
const TelemetryPanel = lazy(() => import("./components/TelemetryPanel"));
const Home = lazy(() => import("./pages/Home"));
const Databases = lazy(() => import("./pages/Databases"));
const DatabasePage = lazy(() => import("./pages/DatabasePage"));
const Explorer = lazy(() => import("./pages/Explorer"));
const Tables = lazy(() => import("./pages/Tables"));
const Columns = lazy(() => import("./pages/Columns"));
const AssetPage = lazy(() => import("./pages/AssetPage"));
const Duplicates = lazy(() => import("./pages/Duplicates"));
const Suggestions = lazy(() => import("./pages/Suggestions"));
const Graph = lazy(() => import("./pages/Graph"));
const Lineage = lazy(() => import("./pages/Lineage"));
const ResultsToCheck = lazy(() => import("./pages/ResultsToCheck"));
const OwnerQuestions = lazy(() => import("./pages/OwnerQuestions"));
const Query = lazy(() => import("./pages/Query"));
const Classifications = lazy(() => import("./pages/Classifications"));
const Owners = lazy(() => import("./pages/Owners"));
const ToadieEntity = lazy(() => import("./pages/ToadieEntity"));
const Login = lazy(() => import("./pages/Login"));
const SsoCallback = lazy(() => import("./pages/SsoCallback"));
const ResetPassword = lazy(() => import("./pages/ResetPassword"));
const ConfirmPasswordReset = lazy(() => import("./pages/ConfirmPasswordReset"));
const Users = lazy(() => import("./pages/Users"));
const UserFeatures = lazy(() => import("./pages/UserFeatures"));
const FeatureFlags = lazy(() => import("./pages/FeatureFlags"));
const IntegrationClients = lazy(() => import("./pages/IntegrationClients"));
const CreateUser = lazy(() => import("./pages/CreateUser"));
const EditUser = lazy(() => import("./pages/EditUser"));
const Settings = lazy(() => import("./pages/Settings"));
const ChangePassword = lazy(() => import("./pages/ChangePassword"));
const Changelog = lazy(() => import("./pages/Changelog"));
const NotFound = lazy(() => import("./pages/NotFound"));

function RouteFallback() {
  return (
    <LoadingBlock mih={200} />
  );
}

function Shell() {
  const { t } = useTranslation();
  const [opened, { toggle, close }] = useDisclosure();
  const { pathname } = useLocation();
  // The telemetry panel: the stored flag is device-level, but a stored `true` shows nothing to a non-admin.
  const panelStored = useTelemetryPanelOpen();
  const showPanel = isAdmin() && panelStored;
  const closePanel = () => setTelemetryPanelOpen(false);

  // The nav model lives in utils/navigation.ts (shared with the command palette): admin-only
  // leaves filtered per session (the routes are guarded too), Toadie-only ones where Toadie is
  // not read, an empty section disappearing with them.
  const toadieRead = useToadieRead() === true;
  const sections = sectionsFor(isAdmin(), toadieRead);
  const activeTo = activeNavPath(
    pathname,
    sections.flatMap((section) => section.items),
  );

  // What waits for a decision: no badge at zero, and none while it is unknown (a failed count is never an error).
  const pendingSuggestions = usePendingSuggestionCount();
  const openOwnerQuestions = useOpenOwnerQuestionCount();
  const counts = { pendingSuggestions, openOwnerQuestions };
  const countOf = (leaf: NavLeaf) => (leaf.badge ? counts[leaf.badge] : 0);

  const renderLeaf = (leaf: NavLeaf) => {
    const active = leaf.to === activeTo;
    const Icon = leaf.icon;
    const count = countOf(leaf);
    // What the badge says: a hundred and more read 99+. The name of the link says the same, so that what is seen is in what is heard.
    const shown = count > 99 ? "99+" : String(count);
    return (
      <NavLink
        key={leaf.to}
        component={RouterLink}
        to={leaf.to}
        active={active}
        aria-current={active ? "page" : undefined}
        // WCAG 2.5.3 (axe: label-content-name-mismatch): the words of the visible text, "Suggestions 12", are in the name in that order,
        // so the name is the label, the number the badge shows, and what the number counts. The space after the label is there because
        // the label and the badge are two boxes: without it the visible text reads "Suggestions12", one word that no name contains.
        aria-label={count > 0 ? t("appShell.nav.waiting", { label: t(leaf.label), n: shown }) : undefined}
        label={count > 0 ? `${t(leaf.label)} ` : t(leaf.label)}
        rightSection={
          count > 0 ? (
            <Badge size="sm" color="orange" circle={count < 10} aria-hidden>
              {shown}
            </Badge>
          ) : undefined
        }
        leftSection={<Icon size={18} stroke={1.5} />}
        onClick={close}
      />
    );
  };

  return (
    <AppShell
      header={{ height: 48 }}
      navbar={{ width: 240, breakpoint: "sm", collapsed: { mobile: !opened } }}
      // The telemetry panel pushes the page on a wide screen; below `lg` it covers the page edge to edge, since a pushed 420 px next to
      // the navbar would leave a sliver.
      aside={{ width: 420, breakpoint: "lg", collapsed: { desktop: !showPanel, mobile: !showPanel } }}
      padding="md"
    >
      <AppShell.Header>
        <a href="#main-content" className="skip-link">
          {t("appShell.skipToContent")}
        </a>
        <Group h={48} px="md" justify="space-between" wrap="nowrap">
          <Group gap="sm" wrap="nowrap">
            <Burger
              opened={opened}
              onClick={toggle}
              hiddenFrom="sm"
              size="sm"
              aria-label={t("appShell.menu")}
              aria-expanded={opened}
              aria-controls="app-menu"
            />
            <Anchor component={RouterLink} to="/" underline="never" c="inherit">
              <Group gap="sm" wrap="nowrap">
                <BrandLogo />
                <Text fw={600} size="md" className={classes.brandText}>
                  {t("appShell.brand")}
                </Text>
              </Group>
            </Anchor>
          </Group>
          <Group gap="sm" wrap="nowrap">
            <CommandPalette />
            <UserMenu />
          </Group>
        </Group>
      </AppShell.Header>

      <AppShell.Navbar id="app-menu" p="xs" data-closed={!opened || undefined}>
        {/* The link list scrolls when it outgrows the viewport; the version stamp stays pinned. */}
        <AppShell.Section grow component={ScrollArea} type="hover" scrollbarSize={6} offsetScrollbars>
          {sections.map((section) => (
            // A labelled, always-open block — never a toggle, so every leaf stays in the DOM
            // for tests and deep links.
            <Box key={section.label} role="group" aria-label={t(section.label)}>
              <Text component="div" className={classes.navSectionLabel}>
                {t(section.label)}
              </Text>
              {section.items.map(renderLeaf)}
            </Box>
          ))}
        </AppShell.Section>
        <AppShell.Section pt="xs" style={{ borderTop: "1px solid var(--mantine-color-default-border)" }}>
          <VersionStamp to="/changelog" ta="center" pt={4} />
        </AppShell.Section>
      </AppShell.Navbar>

      <AppShell.Main id="main-content" tabIndex={-1}>
        {/* A page crash stays inside the main area — header/nav keep working, and navigating
            anywhere remounts the boundary (see components/ErrorBoundary.tsx). The inner
            Suspense keeps the shell mounted while a lazy page chunk loads. */}
        <RouteErrorBoundary>
          <Suspense fallback={<RouteFallback />}>
            <Outlet />
          </Suspense>
        </RouteErrorBoundary>
      </AppShell.Main>

      {showPanel && (
        <AppShell.Aside aria-label={t("telemetry.title")}>
          {/* Outside every route boundary: its own, with a way to close it (the open flag survives a reload). */}
          <ErrorBoundary fallback={<TelemetryPanelCrash onClose={closePanel} />}>
            <Suspense fallback={<LoadingBlock />}>
              <TelemetryPanel onClose={closePanel} />
            </Suspense>
          </ErrorBoundary>
        </AppShell.Aside>
      )}
    </AppShell>
  );
}

/** The last resort for a crash of the shell itself: the router would otherwise show a page of its own. */
function Root() {
  return (
    <ErrorBoundary>
      <Suspense fallback={<RouteFallback />}>
        <Outlet />
      </Suspense>
    </ErrorBoundary>
  );
}

/** A data router, because only that can hold a navigation away from unsaved text (`components/DiscardGuard.tsx`). */
export const appRoutes = createRoutesFromElements(
  <Route element={<Root />}>
    <Route
      path="/login"
      element={
        <RedirectIfAuthed>
          <Login />
        </RedirectIfAuthed>
      }
    />
    {/* Public and deliberately NOT inside RedirectIfAuthed: a signed-in browser finishing an SSO
        attempt must still consume its one-time code (switching accounts, or replacing a stale session). */}
    <Route path="/login/sso" element={<SsoCallback />} />
    <Route path="/reset-password" element={<ResetPassword />} />
    <Route path="/reset-password/confirm" element={<ConfirmPasswordReset />} />
    <Route element={<RequireAuth />}>
      <Route element={<Shell />}>
        <Route index element={<Home />} />
        <Route path="databases" element={<Databases />} />
        <Route path="databases/:id" element={<DatabasePage />} />
        <Route path="explorer" element={<Explorer />} />
        <Route path="tables" element={<Tables />} />
        <Route path="columns" element={<Columns />} />
        <Route path="assets/:id" element={<AssetPage />} />
        <Route path="duplicates" element={<Duplicates />} />
        <Route path="suggestions" element={<Suggestions />} />
        <Route path="graph" element={<Graph />} />
        <Route path="lineage" element={<Lineage />} />
        <Route path="results-to-check" element={<ResultsToCheck />} />
        <Route path="owner-questions" element={<OwnerQuestions />} />
        <Route path="query" element={<Query />} />
        <Route path="classifications" element={<Classifications />} />
        <Route path="owners" element={<Owners />} />
        {/* A PUBLIC, STABLE ADDRESS: Toadie shows `<hypatia>/toadie/<blueprint>/<identifier>` on its own entity pages (a calculated
            property), so renaming this path breaks every one of them. Guarded by e2e/tests/toadie-entity.spec.ts;
            .claude/docs/web/toadie.md "The page Toadie opens". The page decodes the two parts itself, once (toadieEntityOfPath). */}
        <Route path="toadie/:blueprint/:identifier" element={<ToadieEntity />} />
        <Route path="users" element={<Users />} />
        <Route path="users/new" element={<CreateUser />} />
        <Route path="users/:id/edit" element={<EditUser />} />
        <Route path="users/:id/features" element={<UserFeatures />} />
        <Route path="feature-flags" element={<FeatureFlags />} />
        <Route path="integration-clients" element={<IntegrationClients />} />
        <Route path="settings" element={<Settings />} />
        <Route path="change-password" element={<ChangePassword />} />
        <Route path="changelog" element={<Changelog />} />
        {/* The authenticated catch-all — LAST child, never feature-gated. */}
        <Route path="*" element={<NotFound />} />
      </Route>
    </Route>
  </Route>,
);

export default function App() {
  const [router] = useState(() => createBrowserRouter(appRoutes));
  return <RouterProvider router={router} />;
}
