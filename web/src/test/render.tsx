/* eslint-disable react-refresh/only-export-components */
// -- test scaffolding: the wrapper exports helpers beside the component; fast-refresh is irrelevant under vitest
import { type ReactElement } from "react";
import { render, type RenderOptions } from "@testing-library/react";
import { MantineProvider } from "@mantine/core";
import { createMemoryRouter, MemoryRouter, RouterProvider, type MemoryRouterProps, type RouteObject } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import LocalizedDefaults from "../components/LocalizedDefaults";
import { theme } from "../theme";

/** The app theme with reduced motion respected — paired with setup.ts's `matchMedia` wrapper (which answers the reduced-motion query Mantine's real `useReducedMotion` reads), every Transition completes synchronously. */
const TEST_THEME = { ...theme, respectReducedMotion: true };

interface Options extends Omit<RenderOptions, "wrapper"> {
  route?: NonNullable<MemoryRouterProps["initialEntries"]>[number];
  /** A client the test owns, to inspect its cache or observers; default a fresh one with retries off. */
  queryClient?: QueryClient;
  /** Draws dialogs outside their place in the page, as the app does: for what depends on where a dialog's events go. */
  portals?: boolean;
}

export function renderWithProviders(ui: ReactElement, options: Options = {}) {
  const { route = "/", queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } }), portals = false, ...rest } = options;
  return render(ui, {
    wrapper: ({ children }) => (
      <MantineProvider env={portals ? "default" : "test"} theme={TEST_THEME}>
        <LocalizedDefaults>
          <QueryClientProvider client={queryClient}>
            <MemoryRouter initialEntries={[route]}>{children}</MemoryRouter>
          </QueryClientProvider>
        </LocalizedDefaults>
      </MantineProvider>
    ),
    ...rest,
  });
}

/**
 * The same providers around a DATA router built from `routes`, for what depends on how the real router moves (an address
 * replaced, back and forward, a link between two addresses of one page). The router comes back to be driven: `router.navigate(-1)`.
 */
export function renderWithRouter(
  routes: RouteObject[],
  {
    entries,
    queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } }),
  }: { entries: NonNullable<MemoryRouterProps["initialEntries"]>; queryClient?: QueryClient },
) {
  const router = createMemoryRouter(routes, { initialEntries: entries });
  const result = render(
    <MantineProvider env="test" theme={TEST_THEME}>
      <LocalizedDefaults>
        <QueryClientProvider client={queryClient}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </LocalizedDefaults>
    </MantineProvider>,
  );
  return { router, ...result };
}

export * from "@testing-library/react";
