import { Button, Select, Switch, Text, TextInput } from "@mantine/core";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { useScheduleFields, type NextImport, type Schedule, type StoredSchedule } from "../hooks/useScheduleFields";
import { IMPORT_INTERVALS, intervalLabel } from "../utils/databaseVocabulary";
import { browserZone, sameZone, zoneKnown, zoneLabel } from "../utils/localDateTime";

const NEVER = "0";

function mailHint(stored: StoredSchedule, t: TFunction): string {
  if (!stored) return t("databases.form.scheduleMailHint");
  return stored.setByName === null ? t("databases.form.scheduleNobody") : t("databases.form.scheduleSetBy", { name: stored.setByName });
}

/** The hint under the field: what the times follow, and when that is not the zone the field shows. */
function NextImportHint({ schedule, next, stored, onFollowMine }: { schedule: Schedule; next: NextImport; stored: StoredSchedule; onFollowMine: () => void }) {
  const { t, i18n } = useTranslation();
  const mine = browserZone();
  const zone = t("databases.form.nextImportZone", { zone: zoneLabel(mine, i18n.language, next.zoneAt) });
  if (!next.sent && stored !== null && !sameZone(stored.timeZone, mine)) {
    const other = zoneKnown(stored.timeZone)
      ? t("databases.form.nextImportOtherZone", { stored: zoneLabel(stored.timeZone, i18n.language, stored.nextAt) })
      : t("databases.form.nextImportUnknownZone");
    return (
      <>
        {zone}
        <br />
        {other}{" "}
        <Button variant="subtle" size="compact-xs" onClick={onFollowMine}>
          {t("databases.form.nextImportFollow")}
        </Button>
      </>
    );
  }
  return (
    <>
      {zone}
      <br />
      {t(schedule.everyHours % 24 === 0 ? "databases.form.nextImportHint" : "databases.form.nextImportHintHours")}
    </>
  );
}

/** When imports start by themselves. `stored` names who set that, for whoever changes it takes it over. */
export default function ScheduleFields({
  fields,
  stored,
}: {
  fields: ReturnType<typeof useScheduleFields>;
  stored: StoredSchedule;
}) {
  const { t } = useTranslation();
  const { schedule, next, change } = fields;
  const hours = schedule?.everyHours;
  const choices = hours === undefined || IMPORT_INTERVALS.includes(hours) ? IMPORT_INTERVALS : [...IMPORT_INTERVALS, hours];
  return (
    <>
      <Select
        label={t("databases.form.schedule")}
        description={t("databases.form.scheduleHint")}
        data={[
          { value: NEVER, label: t("databases.schedule.never") },
          ...choices.map((one) => ({ value: String(one), label: intervalLabel(one, t) })),
        ]}
        value={String(hours ?? NEVER)}
        onChange={(picked) => picked && change(picked === NEVER ? null : { everyHours: Number(picked), mail: schedule?.mail ?? true })}
        allowDeselect={false}
      />
      {schedule && next && (
        <div>
          <TextInput
            type="datetime-local"
            label={t("databases.form.nextImport")}
            description={<NextImportHint schedule={schedule} next={next} stored={stored} onFollowMine={fields.followMine} />}
            value={next.text}
            max={next.max}
            onChange={(e) => fields.type(e.currentTarget.value)}
            error={next.problem && t(next.problem === "invalid" ? "databases.form.nextImportInvalid" : "databases.form.nextImportTooFar")}
            required
          />
          {next.skippedTo && (
            <Text size="xs" c="orange" mt={4}>
              {t("databases.form.nextImportSkipped", { time: next.skippedTo })}
            </Text>
          )}
        </div>
      )}
      {schedule && (
        <Switch
          label={t("databases.form.scheduleMail")}
          description={mailHint(stored, t)}
          checked={schedule.mail}
          onChange={(e) => change({ ...schedule, mail: e.currentTarget.checked })}
        />
      )}
    </>
  );
}
