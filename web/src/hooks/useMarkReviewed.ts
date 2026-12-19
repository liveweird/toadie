import { useState } from "react";
import { useDisclosure } from "@mantine/hooks";
import { useMutation, useQueryClient, type UseMutationResult } from "@tanstack/react-query";
import { markEntityReviewed } from "../api/entityReview";
import { ApiError } from "../api/http";
import { showSuccessToast } from "../utils/toast";
import { useTranslation } from "react-i18next";

/** The copy of an entity a person is looking at: its id and the `updatedAt` they saw. */
type ReviewTarget = { id: number; identifier: string; updatedAt: number };

export type MarkReviewed = {
  target: ReviewTarget | null;
  opened: boolean;
  request: (target: ReviewTarget) => void;
  cancel: () => void;
  confirm: () => void;
  /** After a `409`/`404`: refresh what the screen shows, then close. Never marks. */
  reload: () => void;
  mutation: UseMutationResult<void, Error, ReviewTarget>;
};

/**
 * The "Mark as reviewed" flow (2.72.0): request → confirm → `POST …/review` carrying the
 * `updatedAt` the person saw → toast + the `["entities"]` prefix refreshed (list, page, history,
 * the due/overdue overlay). The hook owns the modal state (`components/MarkReviewedModal.tsx`
 * renders it, the `useDeleteConfirm` split). A `409 urn:toadie:entity-changed` is NOT retried and
 * never turned into an unguarded mark: the modal says the entity changed and offers `reload`,
 * which refreshes the screen's queries and runs the caller's own re-read (`onReload` — the editor
 * re-seeds its clean form there) so the person looks at the current copy before marking again.
 */
export function useMarkReviewed(onReload?: () => unknown): MarkReviewed {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [target, setTarget] = useState<ReviewTarget | null>(null);
  const [opened, { open, close }] = useDisclosure(false);

  const mutation = useMutation({
    mutationFn: (row: ReviewTarget) => markEntityReviewed(row.id, row.updatedAt),
    onSuccess: async () => {
      close();
      showSuccessToast(t("entityReview.toast.marked"));
      await queryClient.invalidateQueries({ queryKey: ["entities"] });
    },
    // A row deleted behind the person's back: the screen refreshes while the modal says so.
    onError: (err) => {
      if (err instanceof ApiError && err.status === 404) void queryClient.invalidateQueries({ queryKey: ["entities"] });
    },
  });

  function request(row: ReviewTarget) {
    setTarget(row);
    mutation.reset();
    open();
  }
  // Closing keeps the target and the verdict, so the modal does not switch back to its confirm button while it fades out;
  // `request` is what clears them. `confirm` therefore acts only while the modal is open.
  function cancel() {
    if (!mutation.isPending) close();
  }
  function confirm() {
    if (opened && target) mutation.mutate(target);
  }
  function reload() {
    close();
    void queryClient.invalidateQueries({ queryKey: ["entities"] });
    void onReload?.();
  }

  return { target, opened, request, cancel, confirm, reload, mutation };
}
