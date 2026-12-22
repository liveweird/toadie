import { useState, type ReactNode } from "react";
import { Alert, Button, Group, Modal, Radio, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";

/** What an action on an entity with a source covers: that entity alone, or everything its source file is about. */
export type SourceScope = "entity" | "source";

/**
 * The one question an entity's Export and Sync from source ask (2.91.0): just this entity, or all entities of its source. The caller
 * owns the words, the preselected answer and what follows; `sourceUnavailable` is why "all" cannot be offered right now (the shared
 * count could not be read), and leaves "just this entity" usable.
 */
export default function SourceScopeModal({
  opened,
  title,
  sourceUrl,
  groupLabel,
  labels,
  hints,
  initial,
  sourceUnavailable,
  busy,
  loading,
  confirmLabel,
  error,
  onConfirm,
  onClose,
}: {
  opened: boolean;
  title: string;
  sourceUrl: string;
  groupLabel: string;
  labels: Record<SourceScope, string>;
  hints: Record<SourceScope, string>;
  initial: SourceScope;
  sourceUnavailable: string | null;
  /** The chosen action is running: nothing can be changed or closed. */
  busy?: boolean;
  /** What "all" covers is still being read: the answer cannot be given yet. */
  loading?: boolean;
  confirmLabel: string;
  error?: ReactNode;
  onConfirm: (scope: SourceScope) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Modal
      opened={opened}
      onClose={() => {
        if (!busy) onClose();
      }}
      title={title}
      closeButtonProps={{ "aria-label": t("common.action.close") }}
      centered
    >
      {opened && (
        <ScopeBody
          {...{ sourceUrl, groupLabel, labels, hints, initial, sourceUnavailable, busy, loading, confirmLabel, error, onConfirm, onClose }}
        />
      )}
    </Modal>
  );
}

function ScopeBody({
  sourceUrl,
  groupLabel,
  labels,
  hints,
  initial,
  sourceUnavailable,
  busy = false,
  loading = false,
  confirmLabel,
  error,
  onConfirm,
  onClose,
}: Omit<Parameters<typeof SourceScopeModal>[0], "opened" | "title">) {
  const { t } = useTranslation();
  const [picked, setPicked] = useState<SourceScope>(initial);
  const scope = sourceUnavailable === null ? picked : "entity";
  const options: SourceScope[] = ["entity", "source"];
  return (
    <Stack gap="md">
      <Text size="sm" style={{ overflowWrap: "anywhere" }}>
        {t("sync.sourceLabel")} {sourceUrl}
      </Text>
      <Stack role="radiogroup" aria-label={groupLabel} gap="sm">
        {options.map((option) => (
          <Radio
            key={option}
            name="source-scope"
            value={option}
            checked={scope === option}
            onChange={() => setPicked(option)}
            disabled={busy || (option === "source" && sourceUnavailable !== null)}
            label={labels[option]}
            description={hints[option]}
          />
        ))}
      </Stack>
      {sourceUnavailable !== null && (
        <Alert color="red" variant="light">
          {sourceUnavailable}
        </Alert>
      )}
      {error}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose} disabled={busy} data-autofocus>
          {t("common.action.cancel")}
        </Button>
        <Button onClick={() => onConfirm(scope)} loading={busy || loading}>
          {confirmLabel}
        </Button>
      </Group>
    </Stack>
  );
}
