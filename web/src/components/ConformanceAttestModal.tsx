import { useRef, useState } from "react";
import { Alert, Box, Button, Group, Modal, Radio, Stack, Text, Textarea, TextInput, VisuallyHidden } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import {
  createEntityConformanceAttestation,
  getConformanceRule,
  listEntityConformanceAttestations,
  type ConformanceAttestationRequest,
} from "../api/conformance";
import { ApiError } from "../api/http";
import { isEvidenceUrl, NOTE_MAX, overrideInstructions } from "../utils/conformance";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import ConformanceRecordOrigin from "./ConformanceRecordOrigin";
import ConformanceReviewCell from "./ConformanceReviewCell";
import LoadingBlock from "./LoadingBlock";
import RuleInstructions from "./RuleInstructions";

/** The note counter is announced to assistive technology only from here on (the visible count is always shown). */
const NOTE_ANNOUNCE_FROM = 1800;

/** The earlier reviews listed under the form — the newest few; the rest is a count. */
const HISTORY_PAGE_SIZE = 5;

type Verdict = ConformanceAttestationRequest["verdict"];

/**
 * A person's review of one entity against one MANUAL rule (2.40.0): the rule's instructions as
 * hardened Markdown (`RuleInstructions`, 2.43.0 — the text comes from another application), a verdict
 * with no default, a required note (counted against the server's 2000), an optional `https`
 * evidence link and, below, the earlier reviews of this entity: ALL of them (2.46.0), across the
 * records of the rule — a review from a membership that has since closed, or from a deleted entity
 * with the same identity, is labelled so (`ConformanceRecordOrigin`). Mounted only while open by its
 * caller, so every open starts from a blank form.
 *
 * The write is the server's judgement: the form only pre-checks the bounds it can see, and a
 * refusal (`404` the entity or rule is gone, `409` it is no longer attestable, `400`, `413`,
 * `429`) shows inline in the dialog, never as a toast. The refresh lives in the mutation's OWN
 * options and runs after success AND failure: it refetches the entity's rows and history (the
 * `["entities","conformance",id]` prefix — NOT the whole entity prefix, nothing in the entity
 * changed) and the rule's summary and records.
 */
export default function ConformanceAttestModal({
  entityId,
  ruleKey,
  entity,
  onClose,
}: {
  entityId: number;
  ruleKey: string;
  /** The entity under review: for an `overridden` row the instructions are the override's, matched by identity (2.42.0). */
  entity: { blueprint: string; identifier: string; overridden: boolean };
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [verdict, setVerdict] = useState<Verdict | null>(null);
  const [note, setNote] = useState("");
  const [evidence, setEvidence] = useState("");
  const [attempted, setAttempted] = useState(false);
  const verdictRef = useRef<HTMLInputElement>(null);
  const noteRef = useRef<HTMLTextAreaElement>(null);
  const evidenceRef = useRef<HTMLInputElement>(null);

  const rule = useQuery({
    queryKey: ["conformance", "rule", ruleKey],
    queryFn: () => getConformanceRule(ruleKey),
    // The read is admitted through the server's read ledger (a busy ledger answers 429): the shared `shouldRetryQuery` retries
    // exactly that, so no `retry: false` here. The stored document is large and the dialog is reopened per row: keep it five minutes.
    staleTime: 5 * 60_000,
  });
  const history = useQuery({
    queryKey: ["entities", "conformance", entityId, "attestations", ruleKey, 1],
    queryFn: () => listEntityConformanceAttestations(entityId, ruleKey, 1, HISTORY_PAGE_SIZE),
    retry: false,
  });
  const attest = useMutation({
    mutationFn: (body: ConformanceAttestationRequest) => createEntityConformanceAttestation(entityId, ruleKey, body),
    onSuccess: () => showSuccessToast(t("conformance.attest.toast")),
    onSettled: (_data, error) => {
      // After a SUCCESS the dialog is about to close: its history is not refetched into a dead observer (it is stale
      // already and the next open reads it afresh). After a failure the dialog stays open, so everything refreshes.
      void queryClient.invalidateQueries({
        queryKey: ["entities", "conformance", entityId],
        predicate: (query) => error !== null || query.queryKey[3] !== "attestations",
      });
      void queryClient.invalidateQueries({ queryKey: ["conformance", "summary", ruleKey] });
      void queryClient.invalidateQueries({ queryKey: ["conformance", "records", ruleKey] });
    },
  });

  const trimmedNote = note.trim();
  const trimmedEvidence = evidence.trim();
  const verdictError = attempted && verdict === null ? t("conformance.attest.verdict.required") : undefined;
  // Over the limit is an error the moment it happens; "required" waits for the first submit.
  const noteError =
    trimmedNote.length > NOTE_MAX
      ? t("conformance.attest.note.tooLong", { max: NOTE_MAX })
      : attempted && trimmedNote === ""
        ? t("conformance.attest.note.required")
        : undefined;
  const evidenceError =
    attempted && trimmedEvidence !== "" && !isEvidenceUrl(trimmedEvidence) ? t("conformance.attest.evidence.invalid") : undefined;

  function close() {
    if (!attest.isPending) onClose();
  }

  /** Any edit after a refusal drops the refusal's alert: it no longer describes what Submit would send. */
  function edited() {
    if (attest.isError) attest.reset();
  }

  function submit() {
    setAttempted(true);
    // Focus goes to the first invalid field, in the order they are read.
    if (verdict === null) {
      verdictRef.current?.focus();
      return;
    }
    if (trimmedNote === "" || trimmedNote.length > NOTE_MAX) {
      noteRef.current?.focus();
      return;
    }
    if (trimmedEvidence !== "" && !isEvidenceUrl(trimmedEvidence)) {
      evidenceRef.current?.focus();
      return;
    }
    attest.mutate(
      { verdict, note: trimmedNote, ...(trimmedEvidence === "" ? {} : { evidenceUrl: trimmedEvidence }) },
      { onSuccess: onClose },
    );
  }

  // An override REPLACES the rule's own mode block, so an overridden row never shows the rule's instructions: with no matching
  // MANUAL override (a stale row, an override since removed) the dialog says the instructions could not be loaded.
  const overrideText = entity.overridden && rule.data ? overrideInstructions(rule.data, entity) : null;
  const instructionsUnavailable = rule.isError || (entity.overridden && rule.data !== undefined && overrideText === null);
  const instructions = entity.overridden ? (overrideText ?? "") : (rule.data?.enforcement.manual?.instructions ?? "");
  const earlier = history.data;

  return (
    // `returnFocus` is the caller's: the Attest button that opened this may be gone by the time it closes.
    <Modal opened onClose={close} title={t("conformance.attest.title", { key: ruleKey })} size="lg" centered returnFocus={false}>
      <Stack gap="md">
        <Stack gap={4}>
          <Text size="sm" fw={500}>
            {t("conformance.attest.instructions")}
          </Text>
          {rule.isPending ? (
            <LoadingBlock py="xs" />
          ) : instructionsUnavailable ? (
            <Text size="sm" c="dimmed">
              {t("conformance.attest.instructionsFailed")}
            </Text>
          ) : (
            <Box
              role="region"
              tabIndex={0}
              aria-label={t("conformance.attest.instructions")}
              p="xs"
              mah={180}
              style={{ overflowY: "auto", border: "1px solid var(--mantine-color-default-border)", borderRadius: "var(--mantine-radius-sm)" }}
            >
              {instructions.trim() === "" ? (
                <Text size="sm" c="dimmed">
                  {t("conformance.attest.noInstructions")}
                </Text>
              ) : (
                <RuleInstructions text={instructions} />
              )}
            </Box>
          )}
        </Stack>

        <Radio.Group
          label={t("conformance.attest.verdict.label")}
          value={verdict ?? ""}
          onChange={(next) => {
            setVerdict(next as Verdict);
            edited();
          }}
          error={verdictError}
          withAsterisk
        >
          <Stack gap="xs" mt="xs">
            <Radio ref={verdictRef} value="PASS" label={t("conformance.attest.verdict.PASS")} />
            <Radio value="FAIL" label={t("conformance.attest.verdict.FAIL")} />
          </Stack>
        </Radio.Group>

        <Textarea
          label={t("conformance.attest.note.label")}
          description={t("conformance.attest.note.counter", { used: trimmedNote.length, max: NOTE_MAX })}
          value={note}
          ref={noteRef}
          onChange={(event) => {
            setNote(event.currentTarget.value);
            edited();
          }}
          error={noteError}
          withAsterisk
          autosize
          minRows={3}
          maxRows={8}
        />
        {/* Announced politely, and only close to the limit — never on every keystroke of an ordinary note. */}
        <VisuallyHidden aria-live="polite">
          {trimmedNote.length >= NOTE_ANNOUNCE_FROM ? t("conformance.attest.note.live", { used: trimmedNote.length, max: NOTE_MAX }) : ""}
        </VisuallyHidden>

        <TextInput
          label={t("conformance.attest.evidence.label")}
          description={t("conformance.attest.evidence.hint")}
          placeholder="https://"
          value={evidence}
          ref={evidenceRef}
          onChange={(event) => {
            setEvidence(event.currentTarget.value);
            edited();
          }}
          error={evidenceError}
          autoComplete="off"
        />

        <Stack gap={4}>
          <Text size="sm" fw={500}>
            {t("conformance.attest.history.title")}
          </Text>
          {history.isPending ? (
            <LoadingBlock py="xs" />
          ) : history.isError ? (
            <Text size="sm" c="dimmed">
              {t("conformance.attest.history.loadFailed")} {loadErrorMessage(history.error, t)}
            </Text>
          ) : earlier && earlier.items.length > 0 ? (
            <>
              <Stack gap="xs" component="ul" m={0} p={0} style={{ listStyle: "none" }} aria-label={t("conformance.attest.history.title")}>
                {earlier.items.map((item) => (
                  <li key={item.id}>
                    <ConformanceReviewCell latest={item} note={item.note} />
                    <ConformanceRecordOrigin recordClosedAt={item.recordClosedAt} entityDeleted={item.entityDeleted} />
                  </li>
                ))}
                {earlier.total > earlier.items.length && (
                  <Text component="li" size="xs" c="dimmed">
                    {t("conformance.attest.history.more", { count: earlier.total - earlier.items.length })}
                  </Text>
                )}
              </Stack>
              {/* After the list, not an item of it: the list holds reviews only (e2e counts its listitems). */}
              <Text size="xs" c="dimmed">
                {t("conformance.results.retention")}
              </Text>
            </>
          ) : (
            <Text size="sm" c="dimmed">
              {t("conformance.attest.history.empty")}
            </Text>
          )}
        </Stack>

        {attest.isError && (
          <Alert color="red" variant="light" role="alert">
            {attestErrorMessage(attest.error, t)}
          </Alert>
        )}

        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={close} disabled={attest.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button onClick={submit} loading={attest.isPending}>
            {t("conformance.attest.submit")}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}

/** The write's refusals in the dialog's own words; a `413` has no slot in the shared mapper. */
function attestErrorMessage(err: unknown, t: TFunction): string {
  if (err instanceof ApiError && err.status === 413) return t("conformance.attest.error.tooLarge");
  return saveErrorMessage(err, t, {
    invalid: "conformance.attest.error.invalid",
    notFound: "conformance.attest.error.notFound",
    conflict: "conformance.attest.error.conflict",
    tooManyRequests: "conformance.attest.error.tooManyRequests",
    failedStatus: "conformance.attest.error.failedStatus",
    failed: "conformance.attest.error.failed",
  });
}
