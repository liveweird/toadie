import type { ReactNode } from "react";
import { Alert, Button, Stack } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { useConformanceStatus } from "../hooks/useConformanceEnabled";
import LoadingBlock from "./LoadingBlock";
import PageHeader from "./PageHeader";

/**
 * The route guard of the Conformance pages: the page renders only once the status probe has
 * answered `enabled`. A deep link on a deployment without the feature (or after a failed probe)
 * lands on a plain "not enabled" note instead of a page of failing requests.
 */
export default function ConformanceGate({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const { enabled, loading, isError, refetch } = useConformanceStatus();
  if (loading) return <LoadingBlock />;
  if (isError) {
    // A failed probe says nothing about the flag: offer a retry instead of claiming it is off.
    return (
      <Stack gap="md">
        <PageHeader title={t("conformance.title")} />
        <Alert color="red" variant="light" title={t("conformance.checkFailed")}>
          <Stack gap="xs" align="flex-start">
            {t("conformance.checkFailedHint")}
            <Button size="xs" variant="default" onClick={refetch}>
              {t("conformance.retry")}
            </Button>
          </Stack>
        </Alert>
      </Stack>
    );
  }
  if (!enabled) {
    return (
      <Stack gap="md">
        <PageHeader title={t("conformance.title")} />
        <Alert color="gray" variant="light">
          {t("conformance.disabled")}
        </Alert>
      </Stack>
    );
  }
  return <>{children}</>;
}
