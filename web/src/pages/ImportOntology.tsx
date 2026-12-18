import { useMemo, useState } from "react";
import { useDebouncedValue } from "@mantine/hooks";
import { useTranslation } from "react-i18next";
import { Alert, Button, FileButton, Group, Paper, Pill, Progress, SegmentedControl, Stack, Switch, Text, Textarea, TextInput } from "@mantine/core";
import { useQueryClient } from "@tanstack/react-query";
import { IconDownload, IconFileImport, IconListCheck, IconUpload } from "@tabler/icons-react";
import { isAdmin } from "../api/session";
import { checkBlueprintImport, importBlueprints } from "../api/blueprints";
import { checkEntityImport, fetchEntityUrl, importEntities, type FetchEntityUrlResult } from "../api/entities";
import { reviewEntitySource } from "../api/entitySources";
import {
  allStoredClean,
  anyStored,
  parseOntologySources,
  runImportBatch,
  summarizeStripped,
  type ImportSource,
  type OntologyResultRow,
} from "../utils/ontologyImport";
import { FETCH_URL_ERROR_KEYS, saveErrorMessage } from "../utils/saveError";
import { millisSince } from "../utils/entitySourceSync";
import { normalizeSourceUrl } from "../utils/sourceUrl";
import { useBlueprints } from "../hooks/useBlueprints";
import { ENTITY_SOURCE_REMOTE } from "../hooks/useEntitySources";
import BackstageCatalogImport from "../components/BackstageCatalogImport";
import OntologyImportResults from "../components/OntologyImportResults";
import PageHeader from "../components/PageHeader";

function combineSources(pastedText: string, files: readonly ImportSource[], pastedLabel: string): ImportSource[] {
  const sources = [...files];
  if (pastedText.trim()) sources.unshift({ label: pastedLabel, text: pastedText });
  return sources;
}

type ImportSourceKind = "port" | "backstage";

/**
 * The Ontology import page. Two sources share it (conversion phase 5c): the original Port-style
 * JSON batch (default) and a Backstage catalog (YAML) converted through a conversion
 * mapping (`BackstageCatalogImport`) — a switch, not two pages, so the entity-import flow they both
 * end in stays in one place.
 */
export default function ImportOntology() {
  const { t } = useTranslation();
  const [source, setSource] = useState<ImportSourceKind>("port");
  return (
    <Stack gap="md">
      <PageHeader
        title={t("ontology.import.title")}
        description={source === "port" ? t("ontology.import.intro") : t("conversion.import.intro")}
      />
      <SegmentedControl
        data-tour="ontology-import-source"
        aria-label={t("ontology.import.source.label")}
        value={source}
        onChange={(value) => setSource(value as ImportSourceKind)}
        data={[
          { value: "port", label: t("ontology.import.source.port") },
          { value: "backstage", label: t("ontology.import.source.backstage") },
        ]}
        w="fit-content"
      />
      {source === "port" ? <PortJsonImport /> : <BackstageCatalogImport />}
    </Stack>
  );
}

function PortJsonImport() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { blueprints: registryBlueprints } = useBlueprints();

  const [text, setText] = useState("");
  const [files, setFiles] = useState<ImportSource[]>([]);
  const [url, setUrl] = useState("");
  const [fetching, setFetching] = useState(false);
  // The normalized URL the CURRENT text came from — set on a successful fetch, cleared the
  // moment the text changes by typing or a file add/remove. Import passes it as the batch's
  // source reference: every stored ENTITY row starts referenced-and-synced, blueprints never.
  const [fetchedFrom, setFetchedFrom] = useState<string | null>(null);
  // What the server knew about the repository file at fetch time (2.64.0): the location key and the commit read BEFORE the
  // download. Lives and dies with `fetchedFrom` — the moment the text stops being the fetched file there is nothing to record.
  const [fetchedSource, setFetchedSource] = useState<(NonNullable<FetchEntityUrlResult["source"]> & { readAt: number }) | null>(null);
  const [fetchError, setFetchError] = useState<string | null>(null);
  const [replaceExisting, setReplaceExisting] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [checking, setChecking] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [progress, setProgress] = useState<{ sent: number; total: number } | null>(null);
  // The mode discriminates the report: a dry-run's rows are PREDICTIONS ("Would be
  // created"), never to be mislabeled as stored.
  const [results, setResults] = useState<{ mode: "import" | "check"; rows: OntologyResultRow[] } | null>(null);

  const [debouncedText] = useDebouncedValue(text, 300);
  const pastedLabel = t("ontology.import.pastedSource");

  const sources = useMemo(
    () => combineSources(debouncedText, files, pastedLabel),
    [debouncedText, files, pastedLabel],
  );
  const parsed = useMemo(() => parseOntologySources(sources, registryBlueprints), [sources, registryBlueprints]);
  const summary = useMemo(() => summarizeStripped(parsed.documents), [parsed.documents]);
  const canImport = parsed.documents.length > 0 && parsed.errors.length === 0;
  const blueprintCount = parsed.documents.filter((doc) => doc.kind === "blueprint").length;
  const entityCount = parsed.documents.filter((doc) => doc.kind === "entity").length;
  const showNotAdminNotice = !isAdmin() && blueprintCount > 0;

  function clearResults() {
    setResults(null);
  }

  function forgetFetched() {
    setFetchedFrom(null);
    setFetchedSource(null);
  }

  // Best effort: a failed review leaves the location's earlier record in place (it may keep reading "changed"), never the import.
  async function recordReview(source: NonNullable<typeof fetchedSource>) {
    try {
      await reviewEntitySource(source.key, source.revision, millisSince(source.readAt));
    } catch {
      // The import itself succeeded; nothing to undo or report.
    }
  }

  async function handleFiles(pickedFiles: File[]) {
    if (pickedFiles.length === 0) return;
    const picked = await Promise.all(pickedFiles.map(async (file) => ({ label: file.name, text: await file.text() })));
    setFiles((prev) => [...prev, ...picked]);
    forgetFetched();
    clearResults();
  }

  function removeFile(index: number) {
    setFiles((prev) => prev.filter((_, i) => i !== index));
    forgetFetched();
    clearResults();
  }

  // Server-side fetch (any reachable host, not just CORS-friendly ones) of a catalog-info.yaml
  // or a bare/enveloped Port entity JSON document — the `pages/ImportCatalogFiles.tsx` block,
  // one level over; blob-style Git-hosting links are rewritten to their raw form first.
  async function handleFetchUrl() {
    setFetching(true);
    setFetchError(null);
    try {
      const normalized = normalizeSourceUrl(url);
      const readAt = Date.now();
      const fetched = await fetchEntityUrl(normalized);
      setText(fetched.content);
      setFiles([]);
      setFetchedFrom(normalized);
      setFetchedSource(fetched.source ? { ...fetched.source, readAt } : null);
      clearResults();
    } catch (err) {
      setFetchError(saveErrorMessage(err, t, FETCH_URL_ERROR_KEYS));
    } finally {
      setFetching(false);
    }
  }

  async function runBatch(mode: "import" | "check") {
    // Re-parse the LIVE text: the debounced parse above may lag a just-typed edit.
    const current = parseOntologySources(combineSources(text, files, pastedLabel), registryBlueprints);
    if (current.documents.length === 0 || current.errors.length > 0) return;
    const setBusy = mode === "import" ? setSubmitting : setChecking;
    setBusy(true);
    setSubmitError(null);
    setProgress(null);
    // The rows reported so far: a later chunk's failure must still refresh the caches for what the
    // earlier chunks stored, so the invalidation lives in `finally`, not after the happy path.
    let reported: OntologyResultRow[] = [];
    try {
      const rows = await runImportBatch({
        documents: current.documents,
        replaceExisting,
        admin: isAdmin(),
        importBlueprintsChunk: mode === "import" ? importBlueprints : checkBlueprintImport,
        importEntitiesChunk: mode === "import" ? importEntities : checkEntityImport,
        sourceUrl: fetchedFrom ?? undefined,
        onProgress: (sent, total) => setProgress({ sent, total }),
        onRows: (partial) => {
          reported = partial;
          setResults({ mode, rows: partial });
        },
      });
      reported = rows;
      setResults({ mode, rows });
      // A clean import of a fetched repository file leaves its entities reconciled with the file at the commit it was read at,
      // when the server knew it: record it, so the Source locations page can say whether the file changed AFTER this moment.
      if (mode === "import" && fetchedSource != null && allStoredClean(rows)) await recordReview(fetchedSource);
    } catch (err) {
      // Rows already reported via onRows stay visible — only the failure banner is new.
      setSubmitError(
        saveErrorMessage(err, t, {
          failedStatus: "ontology.import.failedStatus",
          failed: "ontology.import.failedNetwork",
        }),
      );
    } finally {
      setBusy(false);
      setProgress(null);
      if (mode === "import" && anyStored(reported)) {
        await queryClient.invalidateQueries({ queryKey: ["blueprints"] });
        await queryClient.invalidateQueries({ queryKey: ["entities"] });
        await queryClient.invalidateQueries({ queryKey: ENTITY_SOURCE_REMOTE });
      }
    }
  }

  return (
    <Stack gap="md">
      <Paper withBorder p="lg" radius="md">
        <Stack gap="md">
          <Group align="flex-end" gap="xs">
            <TextInput
              label={t("ontology.import.urlLabel")}
              placeholder="https://raw.githubusercontent.com/acme/service/main/entity.json"
              value={url}
              onChange={(event) => setUrl(event.currentTarget.value)}
              style={{ flex: 1 }}
            />
            <Button
              variant="default"
              leftSection={<IconDownload size={16} />}
              onClick={() => void handleFetchUrl()}
              disabled={!url.trim()}
              loading={fetching}
            >
              {t("ontology.import.fetchButton")}
            </Button>
          </Group>

          {fetchError && (
            <Alert color="red" variant="light" title={t("ontology.import.urlFailedTitle")}>
              {fetchError}
            </Alert>
          )}

          {fetchedFrom != null && (
            <Text size="sm" c="dimmed">
              {t("ontology.import.sourceHint", { url: fetchedFrom })}
            </Text>
          )}

          <Textarea
            label={t("ontology.import.textareaLabel")}
            placeholder={t("ontology.import.placeholder")}
            value={text}
            onChange={(event) => {
              setText(event.currentTarget.value);
              forgetFetched();
              clearResults();
            }}
            autosize
            minRows={10}
            maxRows={24}
            styles={{ input: { fontFamily: "var(--mantine-font-family-monospace)" } }}
          />

          <Group justify="space-between" align="flex-end">
            <FileButton onChange={(picked) => void handleFiles(picked)} accept=".json,application/json" multiple>
              {(props) => (
                <Button {...props} variant="default" leftSection={<IconUpload size={16} />}>
                  {t("ontology.import.pickFiles")}
                </Button>
              )}
            </FileButton>
            {sources.length > 0 && (
              <Text size="sm" c={parsed.errors.length > 0 ? "red" : "dimmed"}>
                {parsed.errors.length > 0
                  ? t("ontology.import.summaryErrors", { count: parsed.errors.length })
                  : t("ontology.import.summaryReady", { blueprints: blueprintCount, entities: entityCount })}
              </Text>
            )}
          </Group>

          {files.length > 0 && (
            <Pill.Group>
              {files.map((file, index) => (
                <Pill
                  key={`${file.label}-${index}`}
                  withRemoveButton
                  onRemove={() => removeFile(index)}
                  removeButtonProps={{
                    "aria-label": t("ontology.import.removeFileAria", { name: file.label }),
                    "aria-hidden": false,
                    tabIndex: 0,
                  }}
                >
                  {file.label}
                </Pill>
              ))}
            </Pill.Group>
          )}

          <Switch
            label={t("ontology.import.replaceExisting")}
            description={t("ontology.import.replaceExistingHint")}
            checked={replaceExisting}
            onChange={(event) => {
              setReplaceExisting(event.currentTarget.checked);
              clearResults();
            }}
          />
        </Stack>
      </Paper>

      {parsed.errors.length > 0 && (
        <Alert color="red" variant="light" title={t("ontology.import.parseErrorsTitle")}>
          <Stack gap={4}>
            {parsed.errors.map((error, i) => (
              <Text size="sm" key={`${error.source}-${error.index ?? "syntax"}-${i}`}>
                {error.source}: {error.message}
              </Text>
            ))}
          </Stack>
        </Alert>
      )}

      {(summary.strippedCount > 0 || summary.strippedComputedCount > 0) && (
        <Alert color="gray" variant="light" title={t("ontology.import.strippedTitle")}>
          <Stack gap={4}>
            {summary.strippedCount > 0 && (
              <Text size="sm">
                {t("ontology.import.strippedKeys", { count: summary.strippedCount, keys: summary.strippedKeys.join(", ") })}
              </Text>
            )}
            {summary.strippedComputedCount > 0 && (
              <Text size="sm">
                {t("ontology.import.strippedComputed", {
                  count: summary.strippedComputedCount,
                  keys: summary.strippedComputedKeys.join(", "),
                })}
              </Text>
            )}
          </Stack>
        </Alert>
      )}

      {showNotAdminNotice && (
        <Alert color="orange" variant="light" title={t("ontology.import.notAdminTitle")}>
          {t("ontology.import.notAdminBody", { count: blueprintCount })}
        </Alert>
      )}

      {submitError && (
        <Alert color="red" variant="light" title={t("ontology.import.failedTitle")}>
          {submitError}
        </Alert>
      )}

      {progress && (
        <Progress
          value={(progress.sent / progress.total) * 100}
          aria-label={t("ontology.import.progress", { current: progress.sent, total: progress.total })}
        />
      )}

      {results && <OntologyImportResults rows={results.rows} mode={results.mode} showSource={sources.length > 1} />}

      <Group justify="flex-end">
        <Group gap="xs">
          <Button
            variant="default"
            leftSection={<IconListCheck size={16} />}
            onClick={() => void runBatch("check")}
            disabled={!canImport}
            loading={checking}
          >
            {t("ontology.import.checkButton")}
          </Button>
          <Button
            leftSection={<IconFileImport size={16} />}
            onClick={() => void runBatch("import")}
            disabled={!canImport}
            loading={submitting}
          >
            {t("ontology.import.importButton")}
          </Button>
        </Group>
      </Group>
    </Stack>
  );
}
