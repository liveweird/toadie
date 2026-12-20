import { useTranslation } from "react-i18next";
import { Alert, Button, Stack, Text } from "@mantine/core";
import type { useGraphLayout } from "../hooks/useGraphLayout";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";

/**
 * The Entity graph's layout-persistence strip: the saved layout loading, its load failure with
 * Retry, a failed save with Retry, and the saving / pending notices. Nothing renders while the
 * document is saved and idle. Every status is a named `role="status"` text or a red Alert, the
 * shapes the page tests and the e2e spec locate.
 */
export default function EntityGraphLayoutStatus({ layout }: { layout: ReturnType<typeof useGraphLayout> }) {
  const { t } = useTranslation();
  return (
    <>
      {layout.phase === "loading" && (
        <Text role="status" aria-label={t("entityGraph.layout.loading")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("entityGraph.layout.loading")}
        </Text>
      )}
      {layout.phase === "loadError" && (
        <Alert color="red" variant="light" title={t("entityGraph.layout.loadFailed")} style={{ flexShrink: 0 }}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{loadErrorMessage(layout.loadError, t)}</Text>
            <Button variant="default" size="xs" onClick={layout.retryLoad}>
              {t("entityGraph.layout.retryLoad")}
            </Button>
          </Stack>
        </Alert>
      )}
      {layout.saveError != null && (
        <Alert color="red" variant="light" title={t("entityGraph.layout.saveFailed")} style={{ flexShrink: 0 }}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{saveErrorMessage(layout.saveError, t, {
              // The layout document caps positions and collapsed ids (1,000 each, server-side).
              invalid: "common.graphLayout.saveLimit",
              failedStatus: "common.error.saveFailedStatus",
              failed: "common.error.saveFailedNetwork",
            })}</Text>
            <Button variant="default" size="xs" onClick={layout.retrySave}>
              {t("entityGraph.layout.retrySave")}
            </Button>
          </Stack>
        </Alert>
      )}
      {!layout.saveError && layout.saving && (
        <Text role="status" aria-label={t("entityGraph.layout.saving")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("entityGraph.layout.saving")}
        </Text>
      )}
      {!layout.saveError && !layout.saving && layout.pending && (
        <Text role="status" aria-label={t("entityGraph.layout.pending")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("entityGraph.layout.pending")}
        </Text>
      )}
    </>
  );
}
