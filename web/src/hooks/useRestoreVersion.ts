import { useState } from "react";
import { useDisclosure } from "@mantine/hooks";
import { useMutation, useQueryClient, type UseMutationResult } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { restoreEntityVersion } from "../api/entityVersions";
import { showSuccessToast } from "../utils/toast";

/** The restore the person confirmed: the version, and the stamp of the entity they compared it with. */
type RestoreCall = { version: number; expectedUpdatedAt: number };

export type RestoreVersion = {
  /** The version the dialog is (or was last) about; kept while the dialog fades out. */
  version: number | null;
  opened: boolean;
  request: (version: number) => void;
  cancel: () => void;
  confirm: (expectedUpdatedAt: number) => void;
  mutation: UseMutationResult<number | undefined, Error, RestoreCall>;
};

/**
 * The "Restore this version" flow (2.78.0, the `useMarkReviewed` split): request → the dialog compares and checks
 * (`components/RestoreVersionModal.tsx`) → `POST …/restore` with the stamp of the checked entity → toast + the `["entities"]` prefix
 * refreshed. A refusal keeps the dialog open and is never retried unguarded. `onRestored` runs as soon as the restore succeeded, BEFORE the
 * refresh: by the time that ends the person may have moved on, and nothing may navigate or take focus then.
 */
export function useRestoreVersion(entityId: number, onRestored: () => void): RestoreVersion {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [version, setVersion] = useState<number | null>(null);
  const [opened, { open, close }] = useDisclosure(false);

  const mutation = useMutation({
    mutationFn: (call: RestoreCall) => restoreEntityVersion(entityId, call.version, call.expectedUpdatedAt),
    onSuccess: async (newVersion, call) => {
      close();
      onRestored();
      // No number: the entity already held the content when the restore arrived, so nothing was written.
      showSuccessToast(
        newVersion === undefined
          ? t("entityVersions.toast.unchanged", { version: call.version })
          : t("entityVersions.toast.restored", { version: call.version, newVersion }),
      );
      await queryClient.invalidateQueries({ queryKey: ["entities"] });
    },
  });

  return {
    version,
    opened,
    request: (next) => {
      setVersion(next);
      mutation.reset();
      open();
    },
    cancel: () => {
      if (!mutation.isPending) close();
    },
    confirm: (expectedUpdatedAt) => {
      if (opened && version !== null) mutation.mutate({ version, expectedUpdatedAt });
    },
    mutation,
  };
}
