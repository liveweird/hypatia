import type { ReactElement } from "react";
import { MantineProvider } from "@mantine/core";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, test, vi } from "vitest";
import type { Classification } from "../api/classifications";
import type { Owner } from "../api/owners";
import ClassificationFormModal from "../components/ClassificationFormModal";
import DatabaseFormModal from "../components/DatabaseFormModal";
import LineageExemptionModal from "../components/LineageExemptionModal";
import MailSettingsModal from "../components/MailSettingsModal";
import OwnerFormModal from "../components/OwnerFormModal";
import ResultsDecisionModal from "../components/ResultsDecisionModal";
import SavedFilterModal from "../components/SavedFilterModal";
import SavedQueryModal from "../components/SavedQueryModal";
import SchemaDocumentModal from "../components/SchemaDocumentModal";
import SsoSettingsModal from "../components/SsoSettingsModal";
import { theme } from "../theme";
import { classificationRef, database } from "./databaseFixtures";
import { jsonResponse } from "./http";
import { mailSettings } from "./mailFixtures";
import { render, screen } from "./render";
import { ssoSettings } from "./ssoFixtures";

/*
 * A dialog that is opened again before it has faded out is about the thing it is opened for now (`useOpening`). With what was typed
 * for the one before, saving would write that over another entry.
 */

const nothing = () => undefined;

const owner = (name: string): Owner =>
  ({ id: name.length, key: name.toLowerCase(), name, contact: null, description: null, assetCount: 0, toadieTeam: null }) as Owner;

const classification = (name: string): Classification =>
  ({ id: name.length, key: name.toLowerCase(), name, category: "PRIVACY", description: "", color: "red", position: 1 }) as unknown as Classification;

const save = { isError: false, isPending: false, error: null, mutate: nothing } as unknown as Parameters<typeof LineageExemptionModal>[0]["save"];

/** Each dialog opened for an entry called `name`, the field to type in, and what the field starts with. */
const DIALOGS: { dialog: string; field: RegExp; starts: (name: string) => string; draw: (opened: boolean, name: string) => ReactElement }[] = [
  {
    dialog: "database",
    field: /^Name/,
    starts: (name) => name,
    draw: (opened, name) => <DatabaseFormModal opened={opened} database={database({ id: name.length, name })} onClose={nothing} />,
  },
  {
    dialog: "classification",
    field: /^Name/,
    starts: (name) => name,
    draw: (opened, name) => (
      <ClassificationFormModal opened={opened} classification={classification(name)} nextPosition={1} onClose={nothing} />
    ),
  },
  {
    dialog: "owner",
    field: /^Name/,
    starts: (name) => name,
    draw: (opened, name) => <OwnerFormModal opened={opened} owner={owner(name)} onClose={nothing} />,
  },
  {
    dialog: "mail settings",
    field: /^Public address/,
    starts: (name) => name,
    draw: (opened, name) => <MailSettingsModal opened={opened} settings={mailSettings({ publicUrl: name })} onClose={nothing} />,
  },
  {
    dialog: "single sign-on settings",
    field: /^Name on the sign-in page/,
    starts: (name) => name,
    draw: (opened, name) => <SsoSettingsModal opened={opened} settings={ssoSettings({ label: name })} onClose={nothing} />,
  },
  {
    dialog: "saved query",
    field: /^Name/,
    starts: (name) => name,
    draw: (opened, name) => (
      <SavedQueryModal opened={opened} title={name} initial={{ name, visibility: "PRIVATE" }} save={async () => nothing()} onClose={nothing} />
    ),
  },
  {
    dialog: "saved filters",
    field: /^Name/,
    starts: (name) => name,
    draw: (opened, name) => (
      <SavedFilterModal opened={opened} title={name} initial={{ name, visibility: "PRIVATE" }} save={async () => nothing()} onClose={nothing} />
    ),
  },
  {
    dialog: "one decision that a result does not need a classification",
    field: /^Why/,
    starts: () => "",
    draw: (opened, name) => (
      <LineageExemptionModal
        opened={opened}
        classification={classificationRef()}
        fromId={1}
        toId={name.length}
        from="orders.email"
        to={name}
        save={save}
        errorMessage={() => ""}
        onClose={nothing}
        onDone={nothing}
      />
    ),
  },
  {
    dialog: "several such decisions",
    field: /^Why/,
    starts: () => "",
    draw: (opened, name) => (
      <ResultsDecisionModal opened={opened} count={name.length} running={false} progress={null} stopped={null} onClose={nothing} onSubmit={nothing} />
    ),
  },
  {
    dialog: "schema document",
    field: /./,
    starts: () => "",
    draw: (opened, name) => <SchemaDocumentModal opened={opened} databaseId={name.length} onClose={nothing} onFinished={nothing} />,
  },
];

describe("a dialog opened again before it has faded out", () => {
  beforeEach(() => {
    vi.stubGlobal("fetch", async () => jsonResponse(404, { status: 404, title: "Not Found" }));
  });

  test.each(DIALOGS)("starts anew: $dialog", async ({ field, starts, draw }) => {
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    // Not the providers of the other tests: there a dialog is gone at once, and it is the fading that this is about.
    const around = (ui: ReactElement) => (
      <MantineProvider theme={theme}>
        <QueryClientProvider client={queryClient}>
          <MemoryRouter>{ui}</MemoryRouter>
        </QueryClientProvider>
      </MantineProvider>
    );
    const user = userEvent.setup();
    const input = () => screen.findByRole("textbox", { name: field });
    const { rerender } = render(around(draw(true, "Billing")));
    expect(await input()).toHaveValue(starts("Billing"));
    await user.type(await input(), "typed");
    expect(await input()).toHaveValue(`${starts("Billing")}typed`);

    rerender(around(draw(false, "Billing")));
    expect(screen.getByRole("textbox", { name: field })).toBeInTheDocument();
    rerender(around(draw(true, "Warehouse")));

    expect(await input()).toHaveValue(starts("Warehouse"));
  });
});
