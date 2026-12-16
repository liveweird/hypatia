import {
  IconColumns3,
  IconDatabase,
  IconEye,
  IconFolders,
  IconKey,
  IconTable,
  type IconProps,
} from "@tabler/icons-react";
import type { AssetKind, TableType } from "../api/assets";

/** The one icon per level of the catalog, with views and key patterns told apart from tables. Decorative. */
export default function AssetIcon({
  kind,
  tableType,
  ...props
}: { kind: AssetKind; tableType?: TableType | null } & IconProps) {
  const iconProps = { size: 16, stroke: 1.5, "aria-hidden": true, ...props } as const;
  switch (kind) {
    case "DATABASE":
      return <IconDatabase {...iconProps} />;
    case "SCHEMA":
      return <IconFolders {...iconProps} />;
    case "COLUMN":
      return <IconColumns3 {...iconProps} />;
    case "TABLE":
      if (tableType === "VIEW" || tableType === "MATERIALIZED_VIEW") return <IconEye {...iconProps} />;
      if (tableType === "KEY_PATTERN") return <IconKey {...iconProps} />;
      return <IconTable {...iconProps} />;
  }
}
