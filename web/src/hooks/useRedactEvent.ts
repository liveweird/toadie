import { useState } from "react";
import { useDisclosure } from "@mantine/hooks";
import { useMutation, useQueryClient, type UseMutationResult } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { redactEntityEvent } from "../api/entities";
import { showSuccessToast } from "../utils/toast";

/** The history entry the dialog is about, already worded for the viewer. */
type RedactTarget = { id: number; fields: string; who: string; when: number };

export type RedactEvent = {
  target: RedactTarget | null;
  opened: boolean;
  /** True once the values are gone: the control that opened the dialog is too, so focus must not go back to it. */
  done: boolean;
  request: (target: RedactTarget) => void;
  cancel: () => void;
  confirm: (includeRelated: boolean) => void;
  mutation: UseMutationResult<number, Error, { eventId: number; includeRelated: boolean }>;
};

/**
 * The "Remove recorded values" flow (2.79.0, the `useMarkReviewed` split): request → `components/RedactEventModal.tsx` confirms →
 * `POST …/redact` → toast + this entity's History refreshed. Only the History: nothing else of the entity changed, and the editor
 * around it may hold unsaved input. `onDone` runs before the refresh.
 */
export function useRedactEvent(entityId: number, onDone: () => void): RedactEvent {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [target, setTarget] = useState<RedactTarget | null>(null);
  const [done, setDone] = useState(false);
  const [opened, { open, close }] = useDisclosure(false);

  const mutation = useMutation({
    mutationFn: (call: { eventId: number; includeRelated: boolean }) =>
      redactEntityEvent(entityId, call.eventId, call.includeRelated),
    onSuccess: async (count) => {
      setDone(true);
      close();
      onDone();
      showSuccessToast(count === 0 ? t("entities.redact.nothing") : t("entities.redact.removed", { count }));
      await queryClient.invalidateQueries({ queryKey: ["entities", "events", entityId] });
    },
  });

  return {
    target,
    opened,
    done,
    request: (next) => {
      setTarget(next);
      setDone(false);
      mutation.reset();
      open();
    },
    cancel: () => {
      if (!mutation.isPending) close();
    },
    confirm: (includeRelated) => {
      if (opened && target) mutation.mutate({ eventId: target.id, includeRelated });
    },
    mutation,
  };
}
