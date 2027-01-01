import { useCallback, useEffect, useRef, useState } from "react";
import { ActionIcon, Alert, Badge, Group, Menu, Select, Text } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconCheck, IconDeviceFloppy, IconDotsVertical, IconPencil, IconRefresh, IconTrash } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { useLocation, useNavigate, useNavigationType } from "react-router-dom";
import { ApiError } from "../api/http";
import {
  createSavedFilter,
  deleteSavedFilter,
  getSavedFilter,
  listSavedFilters,
  savedFiltersKey,
  updateSavedFilter,
  type FilterView,
  type SavedFilter,
} from "../api/savedFilters";
import { getUserId } from "../api/session";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { openedFilterOf, type SavedState } from "../utils/savedFilterParams";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import ConfirmDeleteModal from "./ConfirmDeleteModal";
import MarkedName from "./MarkedName";
import SavedFilterModal from "./SavedFilterModal";

const isGone = (error: unknown) => error instanceof ApiError && error.status === 404;

/** Whose they are and that only that person changes them, the name isolated from the sentence around it. */
function ReadOnlyNote({ author }: { author: string }) {
  const { t } = useTranslation();
  // The sentence around the name, in the words of the language: the name is put in as an element, not as text of the sentence.
  const [before, after] = t("common.saved.readOnly", { author: "\u0000" }).split("\u0000");
  return (
    <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
      {before}
      <MarkedName text={author} />
      {after}
    </Text>
  );
}

/**
 * The saved filters of a page, beside its Filters button: open one (the same page with its parameters, as a link does, so what the
 * person remembers is left alone), save what is on screen as a new one and, for the viewer's own, save changes, rename or share,
 * and delete. Which one is open is kept in the history entry (`location.state`), never in the address.
 */
export default function SavedFilters({
  view,
  filters,
  onSaved,
}: {
  view: FilterView;
  filters: SavedState;
  /** What is on screen was saved, so what was left out of it is no longer news. */
  onSaved?: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const location = useLocation();
  const navigationType = useNavigationType();
  const navigate = useNavigate();
  const list = useQuery({ queryKey: savedFiltersKey(view), queryFn: () => listSavedFilters(view) });
  const items = list.data ?? [];
  const openedId = openedFilterOf(location.state);
  const selected = items.find((item) => item.id === openedId) ?? null;
  const userId = getUserId();
  const own = selected !== null && selected.createdBy === userId;
  const modified = selected !== null && !filters.matches(selected.params);

  const [dialog, setDialog] = useState<"create" | "rename" | null>(null);
  /** A dialog closes itself and no other: a save that ends after its own was closed must not close the one opened since. */
  const closeDialog = (own: "create" | "rename") => setDialog((shown) => (shown === own ? null : shown));
  // The one being renamed, as it was read when asked: the dialog stays about it, also once it is found to be gone.
  const [renaming, setRenaming] = useState<SavedFilter | null>(null);
  const actions = useRef<HTMLButtonElement>(null);

  // Where the page is when an answer arrives, and whether it is still this one.
  const here = useRef(location);
  useEffect(() => {
    here.current = location;
  });
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  /** Says on the entry which saved filters are open, the address as it is. */
  const mark = (id: number | null) => {
    if (!mounted.current) return;
    const { pathname, search } = here.current;
    void navigate({ pathname, search }, { replace: true, state: id === null ? null : { savedFilter: id } });
  };

  // Set while the open one is forgotten because it was found to be gone, which is what the failure on the page says.
  const keepFailure = useRef(false);
  /** Forgets the one that is no more, unless the entry meanwhile says another. */
  const unmark = (id: number) => {
    if (openedFilterOf(here.current.state) === id) mark(null);
  };

  const refresh = () => queryClient.invalidateQueries({ queryKey: savedFiltersKey(view) });
  /** Deleted elsewhere: it is no longer open, and no longer listed. */
  const forgetGone = async (error: unknown, id: number) => {
    if (!isGone(error)) return;
    unmark(id);
    await refresh();
  };

  /** As `forgetGone`, for a failure that the page itself shows. */
  const forgetGoneAndSay = (error: unknown, id: number) => {
    if (isGone(error)) keepFailure.current = openedFilterOf(here.current.state) === id;
    return forgetGone(error, id);
  };

  // A change replaces the whole record, so what it leaves alone is read right before it: the list may be as old as another window.
  const writeBack = useMutation({
    mutationFn: async (saved: SavedFilter) => {
      const params = filters.params();
      const { name, visibility } = await getSavedFilter(saved.id);
      await updateSavedFilter(saved.id, { name, visibility, view, params });
    },
    onSuccess: async () => {
      showSuccessToast(t("common.saved.toast.saved"));
      onSaved?.();
      await refresh();
    },
    onError: (error, saved) => forgetGoneAndSay(error, saved.id),
  });
  const remove = useDeleteConfirm<SavedFilter>({
    mutationFn: async (saved) => {
      try {
        await deleteSavedFilter(saved.id);
      } catch (error) {
        await forgetGone(error, saved.id);
        throw error;
      }
    },
    onSuccess: async (saved) => {
      resetFailure();
      unmark(saved.id);
      await refresh();
    },
    successMessage: t("common.saved.toast.deleted"),
  });

  // The dialog starts from the record as it is now, not as listed.
  const startRename = useMutation({
    mutationFn: (saved: SavedFilter) => getSavedFilter(saved.id),
    onSuccess: (current) => {
      // Not where the person has gone on to another meanwhile.
      if (!mounted.current || openedFilterOf(here.current.state) !== current.id) return;
      setRenaming(current);
      // Never in place of a dialog opened meanwhile.
      setDialog((shown) => shown ?? "rename");
    },
    onError: (error, saved) => forgetGoneAndSay(error, saved.id),
  });

  // What failed was about the one that was open: with another, none or another entry of the history it is no longer news.
  const { reset: resetSave } = writeBack;
  const { reset: resetStart } = startRename;
  const resetFailure = useCallback(() => {
    resetSave();
    resetStart();
  }, [resetSave, resetStart]);
  const about = useRef({ openedId, key: location.key });
  useEffect(() => {
    const before = about.current;
    about.current = { openedId, key: location.key };
    // The page's own replaces of the entry (a changed filter) keep the open one and are no reason.
    const moved = before.key !== location.key && navigationType !== "REPLACE";
    if (before.openedId === openedId && !moved) return;
    if (!keepFailure.current) resetFailure();
    keepFailure.current = false;
  }, [openedId, location.key, navigationType, resetFailure]);
  const failure = writeBack.error ?? startRename.error;

  // The menu item that opened a dialog is gone with its menu, so the keyboard goes to the menu's button.
  const dialogOpen = dialog !== null || remove.opened;
  const hadDialog = useRef(false);
  useEffect(() => {
    if (hadDialog.current && !dialogOpen) actions.current?.focus();
    hadDialog.current = dialogOpen;
  }, [dialogOpen]);

  const open = (value: string) => {
    const saved = items.find((item) => String(item.id) === value);
    if (!saved) return;
    resetFailure();
    // Always this page: what is stored says parameters, never a place.
    void navigate({ pathname: location.pathname, search: filters.searchOf(saved.params) }, { state: { savedFilter: saved.id } });
  };
  /** Forgets which one is open; the filters stay. */
  const forget = () => {
    resetFailure();
    mark(null);
    // The button that did this is gone with the choice.
    actions.current?.focus();
  };

  const mine = items.filter((item) => item.createdBy === userId);
  const shared = items.filter((item) => item.createdBy !== userId);
  const data = [
    ...(mine.length > 0 ? [{ group: t("common.saved.mine"), items: mine.map((f) => ({ value: String(f.id), label: f.name })) }] : []),
    ...(shared.length > 0
      ? [
          {
            group: t("common.saved.shared"),
            items: shared.map((f) => ({
              value: String(f.id),
              label: t("common.saved.sharedLabel", { name: f.name, author: f.createdByName }),
            })),
          },
        ]
      : []),
  ];

  return (
    <>
      <Group gap="xs" wrap="nowrap" maw="100%">
        <Select
          size="xs"
          w={220}
          miw={0}
          aria-label={t("common.saved.pick")}
          placeholder={t("common.saved.none")}
          data={data}
          value={selected === null ? null : String(selected.id)}
          // Also the one that is open, picked again, which is no change: it brings the saved filters back.
          onOptionSubmit={open}
          onChange={(value) => value === null && forget()}
          allowDeselect={false}
          disabled={list.isLoading}
          nothingFoundMessage={list.data?.length === 0 ? t("common.saved.empty") : t("assets.links.noMatch")}
          searchable
          clearable
          clearButtonProps={{
            "aria-label": t("common.saved.clear", { name: selected?.name ?? "" }),
            "aria-hidden": false,
            tabIndex: 0,
          }}
          // A name and who saved it are two things somebody else wrote: each is isolated from the other.
          renderOption={({ option, checked }) => {
            const item = items.find((candidate) => String(candidate.id) === option.value);
            return (
              <Group gap={6} wrap="nowrap">
                {checked && <IconCheck size={14} />}
                <span style={{ overflowWrap: "anywhere" }}>
                  <MarkedName text={item?.name ?? option.label} />
                  {item && item.createdBy !== userId && (
                    <>
                      {" ("}
                      <MarkedName text={item.createdByName} />
                      {")"}
                    </>
                  )}
                </span>
              </Group>
            );
          }}
        />
        {modified && (
          <Badge color="gray" variant="light" style={{ flexShrink: 0 }}>
            {t("common.saved.modified")}
          </Badge>
        )}
        <Menu>
          <Menu.Target>
            <ActionIcon ref={actions} size="md" aria-label={t("common.saved.actions")}>
              <IconDotsVertical size={16} />
            </ActionIcon>
          </Menu.Target>
          <Menu.Dropdown>
            <Menu.Item leftSection={<IconDeviceFloppy size={14} />} onClick={() => setDialog("create")}>
              {t("common.saved.saveNew")}
            </Menu.Item>
            {own && (
              <>
                <Menu.Item
                  leftSection={<IconRefresh size={14} />}
                  onClick={() => writeBack.mutate(selected)}
                  disabled={!modified || writeBack.isPending}
                >
                  {t("common.saved.update")}
                </Menu.Item>
                <Menu.Item
                  leftSection={<IconPencil size={14} />}
                  onClick={() => {
                    resetFailure();
                    startRename.mutate(selected);
                  }}
                  disabled={startRename.isPending}
                >
                  {t("common.saved.rename")}
                </Menu.Item>
                <Menu.Item color="red" leftSection={<IconTrash size={14} />} onClick={() => remove.requestDelete(selected)}>
                  {t("common.action.delete")}
                </Menu.Item>
              </>
            )}
          </Menu.Dropdown>
        </Menu>
      </Group>
      {selected !== null && !own && <ReadOnlyNote author={selected.createdByName} />}
      {list.isError && (
        <Alert color="red" variant="light" w="100%" title={t("common.saved.loadFailed")}>
          {loadErrorMessage(list.error, t)}
        </Alert>
      )}
      {failure !== null && (
        <Alert color="red" variant="light" w="100%" title={t("common.saved.saveFailed")}>
          {saveErrorMessage(failure, t, {
            invalid: "common.saved.invalid",
            forbidden: "common.saved.forbidden",
            notFound: "common.saved.notFound",
            conflict: "common.saved.nameTaken",
            failedStatus: "common.error.saveFailedStatus",
            failed: "common.error.saveFailedNetwork",
          })}
        </Alert>
      )}
      {/* Kept mounted and toggled, as the other dialogs are. */}
      <SavedFilterModal
        opened={dialog === "create"}
        title={t("common.saved.saveNew")}
        initial={{ name: "", visibility: "PRIVATE" }}
        hint={filters.leftOut ? t("common.saved.notSaved") : undefined}
        save={async (values) => {
          const openBefore = openedFilterOf(here.current.state);
          const created = await createSavedFilter({ ...values, view, params: filters.params() });
          showSuccessToast(t("common.saved.toast.created"));
          resetFailure();
          onSaved?.();
          await refresh();
          // Unless another was opened while this was being saved.
          if (openedFilterOf(here.current.state) === openBefore) mark(created.id);
        }}
        onClose={() => closeDialog("create")}
      />
      <SavedFilterModal
        opened={dialog === "rename"}
        title={t("common.saved.rename")}
        initial={{ name: renaming?.name ?? "", visibility: renaming?.visibility ?? "PRIVATE" }}
        save={async (values) => {
          if (renaming === null) return;
          try {
            // A rename keeps what is saved, not what is on screen, and what was left as it was in the dialog is the record's own
            // now: a filter made "only me" in another window is not shared again by a new name.
            const current = await getSavedFilter(renaming.id);
            await updateSavedFilter(renaming.id, {
              name: values.name === renaming.name ? current.name : values.name,
              visibility: values.visibility === renaming.visibility ? current.visibility : values.visibility,
              view,
              params: current.params,
            });
          } catch (error) {
            await forgetGone(error, renaming.id);
            throw error;
          }
          showSuccessToast(t("common.saved.toast.saved"));
          resetFailure();
          await refresh();
        }}
        onClose={() => closeDialog("rename")}
      />
      <ConfirmDeleteModal
        confirm={remove}
        title={t("common.saved.deleteTitle")}
        errorTitle={t("common.saved.deleteFailed")}
        body={(saved) => t("common.saved.deleteBody", { name: saved.name })}
        errorMessage={(error) =>
          saveErrorMessage(error, t, {
            forbidden: "common.saved.forbidden",
            notFound: "common.saved.notFound",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
      />
    </>
  );
}
