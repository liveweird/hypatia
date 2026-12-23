import { useMemo, type ReactNode } from "react";
import { Alert, Group, Select, Text, type ComboboxItem, type ComboboxItemGroup } from "@mantine/core";
import { IconAlertTriangle, IconTag } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { CATEGORY_PALETTE } from "../utils/chartColors";
import type { ColourBy } from "../utils/colourings";
import {
  classificationOptions,
  markStroke,
  NEUTRAL_STROKE,
  TRANSFORMATION_STYLE,
  type ClassificationMarks,
  type Colouring,
  type LineLook,
  type OwnerColours,
  type Transformation,
} from "../utils/lineageColours";
import type { LineageModel } from "../utils/lineageGraph";
import LinkLineSample from "./LinkLineSample";

/** The colourings without a classification: each is one option. */
const PLAIN = ["none", "transformation", "owner"] as const;
const PLAIN_KEYS: Record<(typeof PLAIN)[number], ParseKeys> = {
  none: "lineage.color.none",
  transformation: "assets.links.transformation",
  owner: "catalog.filter.owner",
};

/** The option of a classification: its key behind a word no colouring is called. */
const OPTION_PREFIX = "classification:";

const TRANSFORMATION_KEYS: Record<Transformation, ParseKeys> = {
  COPY: "catalog.transformation.COPY",
  TRANSFORMED: "catalog.transformation.TRANSFORMED",
  AGGREGATED: "catalog.transformation.AGGREGATED",
  NONE: "assets.links.transformationNone",
  MIXED: "lineage.color.mixed",
};

/** A short piece of a line. Decoration: what it stands for is written beside it. */
function LineSample({ look }: { look: LineLook }) {
  return (
    <svg width={32} height={10} aria-hidden="true" style={{ flexShrink: 0 }}>
      <line x1={0} y1={5} x2={32} y2={5} strokeWidth={2} style={{ stroke: look.stroke }} strokeDasharray={look.dash} />
    </svg>
  );
}

/** The band of a box, or for a box without one an empty frame. */
function Swatch({ color }: { color: string | null }) {
  return (
    <span
      aria-hidden="true"
      style={{
        width: 16,
        height: 8,
        flexShrink: 0,
        boxSizing: "border-box",
        background: color ?? "transparent",
        border: color === null ? `1px solid ${NEUTRAL_STROKE}` : undefined,
      }}
    />
  );
}

function Entry({ mark, children }: { mark?: ReactNode; children: ReactNode }) {
  return (
    <Group component="li" role="listitem" gap={6} wrap="nowrap" miw={0}>
      {mark}
      <Text size="xs" style={{ overflowWrap: "anywhere" }}>
        {children}
      </Text>
    </Group>
  );
}

function TransformationEntries() {
  const { t } = useTranslation();
  return (Object.keys(TRANSFORMATION_KEYS) as Transformation[]).map((kind) => (
    <Entry key={kind} mark={<LineSample look={TRANSFORMATION_STYLE[kind]} />}>
      {t(TRANSFORMATION_KEYS[kind])}
    </Entry>
  ));
}

function OwnerEntries({ owners }: { owners: OwnerColours }) {
  const { t } = useTranslation();
  return (
    <>
      {owners.leading.map(({ owner, stroke, tables }) => (
        <Entry key={owner.id} mark={<Swatch color={stroke} />}>
          {t("lineage.color.ownerEntry", { name: owner.name, count: tables })}
        </Entry>
      ))}
      {owners.otherTables > 0 && (
        <Entry mark={<Swatch color={NEUTRAL_STROKE} />}>{t("lineage.color.otherOwners", { count: owners.otherTables })}</Entry>
      )}
      {owners.unownedTables > 0 && (
        <Entry mark={<Swatch color={null} />}>{t("lineage.color.noOwner", { count: owners.unownedTables })}</Entry>
      )}
      <Entry>{t("lineage.color.ownerHint", { max: CATEGORY_PALETTE.length })}</Entry>
    </>
  );
}

/** What a classification draws: what carries it with its line, and what is to check with its own. */
function ClassificationEntries({ marks, model, name }: { marks: ClassificationMarks; model: LineageModel; name: string }) {
  const { t } = useTranslation();
  const partial = model.lineage.linksTruncated && <Entry>{t("lineage.color.partial")}</Entry>;
  if (!marks.classification) {
    return (
      <>
        <Entry>{t("lineage.color.nothingCarries", { name })}</Entry>
        {partial}
      </>
    );
  }
  const stroke = markStroke(marks.classification.color);
  const orange = markStroke("orange");
  return (
    <>
      <Entry
        mark={
          <>
            <IconTag size={12} style={{ color: stroke, flexShrink: 0 }} aria-hidden="true" />
            <LineSample look={{ stroke, dash: undefined }} />
          </>
        }
      >
        {t("lineage.node.carries", { name })}
      </Entry>
      <Entry
        mark={
          <>
            <IconAlertTriangle size={12} style={{ color: orange, flexShrink: 0 }} aria-hidden="true" />
            <LineSample look={{ stroke, dash: "2 4" }} />
          </>
        }
      >
        {t("lineage.color.check")}
      </Entry>
      {partial}
    </>
  );
}

/**
 * The options of the select: the plain colourings, then under "Classification" each classification of the answer by its name,
 * with what is to check of it. The heading, not each option, says what they are, so that the number is not cut off in the box.
 */
function useOptions(model: LineageModel | null, key: string | null) {
  const { t } = useTranslation();
  const classified = useMemo(() => (model ? classificationOptions(model) : []), [model]);
  const items: ComboboxItem[] = classified.map(({ classification: { key: value, name }, checks }) => ({
    value: `${OPTION_PREFIX}${value}`,
    label: checks > 0 ? t("lineage.color.classificationCheck", { name, count: checks }) : name,
  }));
  const found = classified.find((entry) => entry.classification.key === key)?.classification;
  // The key of an address that nothing shown carries is the person's question still: it stays, as itself.
  if (key !== null && !found) items.push({ value: `${OPTION_PREFIX}${key}`, label: key });
  if (model && classified.length === 0) {
    const why = model.lineage.classificationsTruncated ? "lineage.color.marksTruncatedTitle" : "lineage.color.nothingClassified";
    items.push({ value: "nothing", label: t(why), disabled: true });
  }
  const options: (ComboboxItem | ComboboxItemGroup<ComboboxItem>)[] = PLAIN.map((value) => ({ value, label: t(PLAIN_KEYS[value]) }));
  if (items.length > 0) options.push({ group: t("catalog.filter.classification"), items });
  return { options, name: found?.name ?? key };
}

/**
 * The choice of what colours the picture, and the legend of it. Everything told by a colour is told by a dash, a shape or words as
 * well. It changes with the person's choice; nothing here is fetched.
 */
export default function LineageColouring({
  model,
  colouring,
  onChange,
}: {
  /** The answer on screen; null while there is none. */
  model: LineageModel | null;
  colouring: Colouring;
  onChange: (by: ColourBy, key: string | null) => void;
}) {
  const { t } = useTranslation();
  const { by, key, owners, marks } = colouring;
  const { options, name } = useOptions(model, key);
  // A classification without a key is no colouring, and says so.
  let value: string = by;
  if (by === "classification") value = key === null ? "none" : `${OPTION_PREFIX}${key}`;
  const choose = (chosen: string | null) => {
    if (chosen?.startsWith(OPTION_PREFIX)) onChange("classification", chosen.slice(OPTION_PREFIX.length));
    else onChange(PLAIN.find((candidate) => candidate === chosen) ?? "none", null);
  };
  // Lines look as the screen's own where nothing colours them.
  const plain = by === "none" || (by === "classification" && !marks);
  // The answer that carries too many marks to draw, when a classification is asked of it.
  const truncated = by === "classification" && key !== null && model?.lineage.classificationsTruncated ? model : null;
  return (
    <>
      <Select
        size="xs"
        label={t("lineage.color.label")}
        data={options}
        value={value}
        onChange={choose}
        // Picking what is picked must not leave the control with nothing.
        allowDeselect={false}
        w={340}
        maw="100%"
        styles={{ root: { display: "flex", alignItems: "center", gap: 6 }, wrapper: { flex: 1, minWidth: 0 } }}
      />
      <Group component="ul" role="list" aria-label={t("graph.legend.title")} gap="md" m={0} p={0} miw={0} style={{ listStyle: "none", rowGap: 4 }}>
        <Entry mark={plain ? <LinkLineSample kind="DERIVED_FROM" /> : undefined}>{t("lineage.legend")}</Entry>
        {by === "transformation" && <TransformationEntries />}
        {by === "transformation" && model?.lineage.linksTruncated && <Entry>{t("lineage.color.partial")}</Entry>}
        {owners && <OwnerEntries owners={owners} />}
        {marks && model && name !== null && <ClassificationEntries marks={marks} model={model} name={name} />}
      </Group>
      {truncated && (
        <Alert color="orange" variant="light" w="100%" title={t("lineage.color.marksTruncatedTitle")}>
          {t(truncated.lineage.focusId === null ? "lineage.color.marksTruncated" : "lineage.color.marksTruncatedFocus")}
        </Alert>
      )}
    </>
  );
}
