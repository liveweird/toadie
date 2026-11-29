import { Badge, Tooltip } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { scopeHealthText } from "../utils/conformance";

/**
 * A rule's scope health: teal "Healthy" for null, else an orange chip naming the code. The
 * explanation is a Tooltip on a focusable badge, so it opens on hover, keyboard focus AND touch
 * (a bare `title` reaches none of the last two); the rule's own page also prints it in full.
 */
export default function ScopeHealthBadge({ code }: { code: string | null }) {
  const { t } = useTranslation();
  if (code === null) {
    return (
      <Badge variant="light" color="teal" size="sm" tt="none">
        {t("conformance.healthy")}
      </Badge>
    );
  }
  const { label, explain } = scopeHealthText(code, t);
  const badge = (
    <Badge variant="light" color="orange" size="sm" tt="none" tabIndex={explain ? 0 : undefined}>
      {label}
    </Badge>
  );
  if (!explain) return badge;
  return (
    <Tooltip label={explain} multiline w={280} events={{ hover: true, focus: true, touch: true }}>
      {badge}
    </Tooltip>
  );
}
