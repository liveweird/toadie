import { Badge } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ConformanceRecordStatus } from "../api/conformance";
import { STATUS_COLORS, STATUS_LABEL_KEYS } from "../utils/conformance";

/** A record's derived status as a chip — the colour vocabulary lives in `utils/conformance.ts`. */
export default function ConformanceStatusBadge({ status }: { status: ConformanceRecordStatus }) {
  const { t } = useTranslation();
  return (
    <Badge variant="light" color={STATUS_COLORS[status]} size="sm" tt="none">
      {t(STATUS_LABEL_KEYS[status])}
    </Badge>
  );
}
