import { useTranslation } from "react-i18next";
import SwitchCard from "./SwitchCard";

/** The switch of the collection of Hypatia's own figures, which the telemetry panel shows. */
export default function TelemetryCard() {
  const { t } = useTranslation();
  return (
    <SwitchCard
      name="TELEMETRY"
      title={t("settings.switches.telemetry.title")}
      description={t("settings.switches.telemetry.description")}
      switchLabel={t("settings.switches.telemetry.switch")}
      turnedOn={t("settings.switches.telemetry.turnedOn")}
      turnedOff={t("settings.switches.telemetry.turnedOff")}
    />
  );
}
