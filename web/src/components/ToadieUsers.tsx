import { useId, useState } from "react";
import { Anchor, Button, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ToadieReference, ToadieUser } from "../api/toadie";
import { toadieKeys, toadieLabel, toadieTeamName, toadieTitle } from "../utils/toadieEntity";
import { toadieEntityUrl } from "../utils/toadieLinks";
import MarkedName from "./MarkedName";

const WRAP = { overflowWrap: "anywhere" } as const;
const LIST = {
  listStyle: "none",
  margin: 0,
  paddingInlineStart: "var(--mantine-spacing-sm)",
  borderInlineStart: "1px solid var(--mantine-color-default-border)",
} as const;

/** How many of a longer list are shown before the person asks for the rest. */
const FOLDED = 5;

/**
 * Who uses the entity of a reference, according to Toadie: each with a link into Toadie, its teams and the relations that say so.
 * Nothing where the server knows nothing (`usedByTotal` is null), which is never the same as nobody (0).
 */
export default function ToadieUsers({ reference, address }: { reference: ToadieReference; address: string }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const heading = useId();
  const list = useId();
  const { usedBy, usedByTotal } = reference;
  if (usedByTotal === null) return null;
  if (usedByTotal === 0) {
    return (
      <Text size="sm" c="dimmed">
        {t("assets.toadie.users.none")}
      </Text>
    );
  }
  const folds = usedBy.length > FOLDED;
  const shown = folds && !open ? usedBy.slice(0, FOLDED) : usedBy;
  // The server sends only the first of a very long list.
  const more = usedByTotal - usedBy.length;

  return (
    <Stack gap={4} mt={4}>
      <Text size="sm" id={heading}>
        {t("assets.toadie.users.heading")}
      </Text>
      <Stack component="ul" id={list} gap={4} style={LIST} aria-labelledby={heading}>
        {shown.map((user) => (
          <UserLine key={`${user.blueprint} ${user.identifier}`} user={user} address={address} />
        ))}
      </Stack>
      {/* One button that stays where it is in the tree, so that it keeps the keyboard. */}
      {folds && (
        <Button
          variant="default"
          size="compact-sm"
          style={{ alignSelf: "flex-start" }}
          aria-expanded={open}
          aria-controls={list}
          onClick={() => setOpen((was) => !was)}
        >
          {open ? t("assets.toadie.users.showFewer") : t("assets.toadie.users.showAll", { count: usedBy.length })}
        </Button>
      )}
      {more > 0 && shown.length === usedBy.length && (
        <Text size="sm" c="dimmed">
          {t("assets.toadie.users.more", { count: more })}
        </Text>
      )}
    </Stack>
  );
}

function UserLine({ user, address }: { user: ToadieUser; address: string }) {
  const { t } = useTranslation();
  const keys = toadieKeys(user);
  const title = toadieTitle(user);
  return (
    <li>
      <Text size="sm" style={WRAP}>
        <Anchor
          href={toadieEntityUrl(address, user.blueprint, user.identifier)}
          target="_blank"
          rel="noopener noreferrer"
          size="sm"
          fw={500}
          // Underlined: it stands in a line of text, where colour alone would not tell it apart.
          underline="always"
          aria-label={t("assets.toadie.users.open", { entity: toadieLabel(user) })}
        >
          {title === null ? keys : <MarkedName text={title} />}
        </Anchor>
        {user.teams.map((team) => (
          <span key={team.identifier}>
            , <MarkedName text={toadieTeamName(team)} />
          </span>
        ))}{" "}
        (<MarkedName text={user.relations.join(", ")} />)
      </Text>
      {title !== null && (
        <Text size="sm" c="dimmed" style={WRAP}>
          {keys}
        </Text>
      )}
    </li>
  );
}
