import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import ConformanceAttestModal from "./ConformanceAttestModal";
import { conformanceAttestation, conformanceRule, pageOf } from "../test/fixtures";
import { shouldRetryQuery } from "../api/http";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import i18n from "../i18n";

const toast = vi.hoisted(() => vi.fn());
vi.mock("../utils/toast", () => ({ showSuccessToast: toast }));

const RULE = conformanceRule({
  key: "ADR-0007",
  enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions: "Check the TLS config.\n\n* not markdown\n<b>x</b>" }, complyBy: null },
});
const ATTEST = "/api/v1/entities/5/conformance/ADR-0007/attestations";

const ENTITY = { blueprint: "service", identifier: "checkout", overridden: false };

function setup(
  overrides: {
    post?: MockRoute["respond"];
    history?: unknown;
    rule?: MockRoute["respond"];
    entity?: Partial<typeof ENTITY>;
    /** The app's own retry rule (`shouldRetryQuery`, no delay) instead of the suite's no-retry client. */
    appRetry?: boolean;
  } = {},
) {
  const posted: unknown[] = [];
  const fetchMock = mockFetch([
    {
      method: "POST",
      match: ATTEST,
      respond: (url, init) => {
        posted.push(JSON.parse(init?.body as string));
        if (typeof overrides.post === "function") return overrides.post(url, init);
        return jsonResponse(201, conformanceAttestation({ id: 9, note: "ok" }));
      },
    },
    { match: ATTEST, respond: { status: 200, body: overrides.history ?? pageOf([]) } },
    { match: "/api/v1/conformance/rules/ADR-0007", respond: overrides.rule ?? { status: 200, body: RULE } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const onClose = vi.fn();
  const queryClient = new QueryClient({
    defaultOptions: { queries: overrides.appRetry ? { retry: shouldRetryQuery, retryDelay: 0 } : { retry: false } },
  });
  const invalidate = vi.spyOn(queryClient, "invalidateQueries");
  renderWithProviders(<ConformanceAttestModal entityId={5} ruleKey="ADR-0007" entity={{ ...ENTITY, ...overrides.entity }} onClose={onClose} />, { queryClient });
  return { posted, onClose, invalidate, fetchMock, queryClient };
}

async function fill(user: ReturnType<typeof userEvent.setup>, opts: { verdict?: "Passes" | "Fails"; note?: string; evidence?: string }) {
  if (opts.verdict) await user.click(screen.getByRole("radio", { name: new RegExp(`^${opts.verdict}`) }));
  if (opts.note !== undefined) {
    await user.click(screen.getByRole("textbox", { name: /Note/ }));
    await user.paste(opts.note);
  }
  if (opts.evidence !== undefined) {
    await user.click(screen.getByRole("textbox", { name: /Evidence link/ }));
    await user.paste(opts.evidence);
  }
}

const submit = (user: ReturnType<typeof userEvent.setup>) => user.click(screen.getByRole("button", { name: "Submit review" }));

describe("ConformanceAttestModal", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    toast.mockClear();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("is titled with the key and shows the instructions as hardened Markdown", async () => {
    setup();
    expect(await screen.findByRole("dialog", { name: "Attest ADR-0007" })).toBeInTheDocument();
    const region = await screen.findByRole("region", { name: "Review instructions" });
    expect(await within(region).findByText("Check the TLS config.")).toBeInTheDocument();
    // `* x` is a list item now; the raw `<b>` is shown as literal text, never rendered as an element.
    expect(within(region).getByRole("listitem")).toHaveTextContent("not markdown");
    expect(region.querySelector("b")).toBeNull();
    expect(region).toHaveTextContent("<b>x</b>");
  });

  test("the rule read is retried through the app's retry rule when the read ledger answers 429, and is kept for five minutes", async () => {
    let calls = 0;
    const { queryClient } = setup({
      appRetry: true,
      rule: () => {
        calls += 1;
        return calls === 1 ? jsonResponse(429, { title: "Too Many Requests", status: 429 }) : jsonResponse(200, RULE);
      },
    });
    const region = await screen.findByRole("region", { name: "Review instructions" });
    expect(await within(region).findByText("Check the TLS config.")).toBeInTheDocument();
    expect(calls).toBe(2);
    expect(queryClient.getQueryCache().find({ queryKey: ["conformance", "rule", "ADR-0007"] })?.observers[0].options.staleTime).toBe(300_000);
  });

  test("the verdict has no default, and the evidence hint warns about secrets", async () => {
    setup();
    await screen.findByRole("region", { name: "Review instructions" });
    for (const radio of screen.getAllByRole("radio")) expect(radio).not.toBeChecked();
    expect(
      screen.getByText("Visible to everyone who can read this entity and to Hammurabi — never paste a link that contains a secret or token."),
    ).toBeInTheDocument();
  });

  test("an empty submit names each missing field and sends nothing", async () => {
    const user = userEvent.setup();
    const { posted } = setup();
    await submit(user);
    expect(await screen.findByText("Choose a verdict.")).toBeInTheDocument();
    expect(screen.getByText("Write a note.")).toBeInTheDocument();
    expect(posted).toEqual([]);
  });

  test("the counter follows the trimmed note, and a note past 2000 characters is refused before sending", async () => {
    const user = userEvent.setup();
    const { posted } = setup();
    await fill(user, { verdict: "Passes", note: "  abc  " });
    expect(screen.getByText(/3 \/ 2000 characters/)).toBeInTheDocument();
    await user.clear(screen.getByRole("textbox", { name: /Note/ }));
    await user.click(screen.getByRole("textbox", { name: /Note/ }));
    await user.paste("x".repeat(2001));
    await submit(user);
    expect(await screen.findByText("The note is limited to 2000 characters.")).toBeInTheDocument();
    expect(posted).toEqual([]);
  });

  test.each(["http://a.example/x", "https://u:p@a.example/x", "ftp://a.example", "https://a.example/zażółć"])(
    "an evidence link that is not a plain https address (%s) is refused before sending",
    async (evidence) => {
      const user = userEvent.setup();
      const { posted } = setup();
      await fill(user, { verdict: "Passes", note: "ok", evidence });
      await submit(user);
      expect(await screen.findByText(/Enter a plain https address/)).toBeInTheDocument();
      expect(posted).toEqual([]);
    },
  );

  test("a valid review is POSTed trimmed, toasts, closes and refreshes exactly the entity's conformance data and the rule's reads", async () => {
    const user = userEvent.setup();
    const { posted, onClose, invalidate } = setup();
    await fill(user, { verdict: "Fails", note: "  Found plain HTTP.  ", evidence: " https://ev.example/a " });
    await submit(user);

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(posted).toEqual([{ verdict: "FAIL", note: "Found plain HTTP.", evidenceUrl: "https://ev.example/a" }]);
    expect(toast).toHaveBeenCalledWith("Review recorded");
    const keys = invalidate.mock.calls.map((call) => (call[0] as { queryKey: unknown[] }).queryKey);
    expect(keys).toEqual([
      ["entities", "conformance", 5],
      ["conformance", "summary", "ADR-0007"],
      ["conformance", "records", "ADR-0007"],
    ]);
  });

  test("a review without an evidence link omits the member", async () => {
    const user = userEvent.setup();
    const { posted, onClose } = setup();
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    await waitFor(() => expect(onClose).toHaveBeenCalled());
    expect(posted).toEqual([{ verdict: "PASS", note: "ok" }]);
  });

  test("the earlier reviews are listed newest first, with the rest as a count", async () => {
    setup({
      history: pageOf(
        [
          conformanceAttestation({ id: 3, verdict: "FAIL", reporter: "Grace Hopper", note: "second look\nfailed" }),
          conformanceAttestation({ id: 2, reporter: "Ada Reviewer", note: "first look" }),
        ],
        { total: 7 },
      ),
    });
    const list = await screen.findByRole("list", { name: "Earlier reviews" });
    const items = within(list).getAllByRole("listitem");
    expect(items[0]).toHaveTextContent("Failed");
    expect(items[0]).toHaveTextContent("Grace Hopper");
    expect(items[1]).toHaveTextContent("first look");
    expect(items[2]).toHaveTextContent("…and 5 more reviews");
  });

  test("a review of a closed membership or of a deleted entity is labelled; the open record's own review is not", async () => {
    setup({
      history: pageOf([
        conformanceAttestation({ id: 4, note: "open record" }),
        conformanceAttestation({ id: 3, note: "closed record", recordClosedAt: 1_700_000_500_000 }),
        conformanceAttestation({ id: 2, note: "deleted twin", entityDeleted: true, recordClosedAt: 1_700_000_400_000 }),
      ]),
    });
    const list = await screen.findByRole("list", { name: "Earlier reviews" });
    const [open, closed, deleted] = within(list).getAllByRole("listitem");
    expect(open).not.toHaveTextContent("earlier membership");
    expect(open).not.toHaveTextContent("deleted entity");
    expect(closed).toHaveTextContent("From an earlier membership, closed");
    expect(closed).not.toHaveTextContent("deleted entity");
    expect(deleted).toHaveTextContent("Of a deleted entity with the same identifier");
    expect(deleted).toHaveTextContent("From an earlier membership, closed");
  });

  test("the labels read in Polish", async () => {
    await i18n.changeLanguage("pl");
    try {
      setup({ history: pageOf([conformanceAttestation({ id: 2, note: "x", entityDeleted: true, recordClosedAt: 1_700_000_400_000 })]) });
      const list = await screen.findByRole("list", { name: "Wcześniejsze przeglądy" });
      expect(list).toHaveTextContent("Z usuniętej encji o tym samym identyfikatorze");
      expect(list).toHaveTextContent("Z wcześniejszego członkostwa w zakresie, zamkniętego");
    } finally {
      await i18n.changeLanguage("en");
    }
  });

  test("no earlier review reads as the empty note", async () => {
    setup();
    expect(await screen.findByText("No earlier reviews.")).toBeInTheDocument();
    expect(screen.queryByText(/Only the newest results are kept/)).not.toBeInTheDocument();
  });

  test("the earlier reviews end with the retention note (2.88.0)", async () => {
    setup({ history: pageOf([conformanceAttestation({ id: 2, note: "x" })]) });
    const list = await screen.findByRole("list", { name: "Earlier reviews" });
    // The note follows the list; the list holds the reviews only.
    expect(within(list).getAllByRole("listitem")).toHaveLength(1);
    expect(list).not.toHaveTextContent(/Only the newest results are kept/);
    expect(
      screen.getByText(
        "Only the newest results are kept; older ones are removed automatically. The latest verdict of each kind always stays.",
      ),
    ).toBeInTheDocument();
  });

  test("the retention note reads in Polish", async () => {
    await i18n.changeLanguage("pl");
    try {
      setup({ history: pageOf([conformanceAttestation({ id: 2, note: "x" })]) });
      await screen.findByRole("list", { name: "Wcześniejsze przeglądy" });
      expect(screen.getByText(/^Przechowywane są tylko najnowsze wyniki; starsze są usuwane automatycznie\./)).toBeInTheDocument();
    } finally {
      await i18n.changeLanguage("en");
    }
  });

  describe("an overridden row (2.42.0)", () => {
    const withOverride = (override: Partial<ReturnType<typeof conformanceRule>["overrides"][number]>) =>
      conformanceRule({
        key: "ADR-0007",
        enforcement: { mode: "AUTOMATED", automated: { checkId: "tls", freshnessDays: 30 }, manual: null, complyBy: null },
        overrides: [
          {
            entity: { blueprint: "Service", identifier: "CHECKOUT" },
            mode: "MANUAL",
            automated: null,
            manual: { cadenceDays: 30, instructions: "Ask the owner for the audit export.\n<b>x</b>" },
            ...override,
          },
        ],
      });

    test("shows the override's instructions, matched case-insensitively, rendered through the same hardened renderer", async () => {
      setup({ rule: { status: 200, body: withOverride({}) }, entity: { overridden: true } });
      const region = await screen.findByRole("region", { name: "Review instructions" });
      expect(await within(region).findByText(/Ask the owner for the audit export\./)).toBeInTheDocument();
      expect(region.querySelector("b")).toBeNull();
    });

    test("falls back to the could-not-be-loaded text when no override names the entity, never the rule's own instructions", async () => {
      setup({
        rule: { status: 200, body: { ...RULE, overrides: [] } },
        entity: { overridden: true },
      });
      expect(await screen.findByText(/instructions could not be loaded/)).toBeInTheDocument();
      expect(screen.queryByText(/Check the TLS config/)).not.toBeInTheDocument();
    });

    test("an override that is not a MANUAL one falls back the same way", async () => {
      setup({
        rule: { status: 200, body: withOverride({ mode: "AUTOMATED", automated: { checkId: "x", freshnessDays: 3 }, manual: null }) },
        entity: { overridden: true },
      });
      expect(await screen.findByText(/instructions could not be loaded/)).toBeInTheDocument();
    });

    test("a blank override instruction reads as no instructions", async () => {
      setup({
        rule: { status: 200, body: withOverride({ manual: { cadenceDays: 30, instructions: "  " } }) },
        entity: { overridden: true },
      });
      expect(await screen.findByText("This rule has no instructions.")).toBeInTheDocument();
    });

    test("a row that is not overridden keeps the rule's instructions even when an override names the entity", async () => {
      setup({ rule: { status: 200, body: { ...withOverride({}), enforcement: RULE.enforcement } } });
      const region = await screen.findByRole("region", { name: "Review instructions" });
      expect(await within(region).findByText(/Check the TLS config/)).toBeInTheDocument();
    });
  });

  test("a failed instructions load does not block the review", async () => {
    const user = userEvent.setup();
    const { onClose } = setup({ rule: { status: 500, body: { title: "x", status: 500 } } });
    expect(await screen.findByText(/instructions could not be loaded/)).toBeInTheDocument();
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    await waitFor(() => expect(onClose).toHaveBeenCalled());
  });

  test.each([
    [400, /The review was not accepted/],
    [404, /no longer exists/],
    [409, /can no longer be attested/],
    [413, /too large to send/],
    [429, /Too many attestations — wait a moment/],
    [500, /could not be recorded \(status 500\)/],
  ])("a %i answer stays inline in the open dialog, with no toast and no close", async (status, message) => {
    const user = userEvent.setup();
    const { onClose } = setup({ post: () => jsonResponse(status, { title: "x", status }) });
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);

    expect(await screen.findByRole("alert")).toHaveTextContent(message);
    expect(screen.getByRole("dialog", { name: "Attest ADR-0007" })).toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
    expect(toast).not.toHaveBeenCalled();
    // The refusal still refreshes what the editor shows (the row may be gone or its status moved).
  });

  test("a refused review still refreshes", async () => {
    const user = userEvent.setup();
    const { invalidate } = setup({ post: () => jsonResponse(409, { title: "x", status: 409 }) });
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    await screen.findByRole("alert");
    await waitFor(() => expect(invalidate).toHaveBeenCalledTimes(3));
  });

  test("a network failure reads as the generic failure", async () => {
    const user = userEvent.setup();
    setup({
      post: () => {
        throw new TypeError("Failed to fetch");
      },
    });
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    expect(await screen.findByRole("alert")).toHaveTextContent("Check your connection");
  });

  test("closing is ignored while the review is being saved", async () => {
    const user = userEvent.setup();
    let release: (response: Response) => void = () => {};
    const pending = new Promise<Response>((resolve) => {
      release = resolve;
    });
    const { onClose } = setup({ post: () => pending });
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);

    await waitFor(() => expect(screen.getByRole("button", { name: "Cancel" })).toBeDisabled());
    await user.keyboard("{Escape}");
    expect(onClose).not.toHaveBeenCalled();

    release(jsonResponse(201, conformanceAttestation()));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });

  test("Cancel closes an idle dialog", async () => {
    const user = userEvent.setup();
    const { onClose } = setup();
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  test("over the limit is an error as soon as it happens, not only on submit", async () => {
    const user = userEvent.setup();
    setup();
    await fill(user, { note: "x".repeat(2001) });
    expect(await screen.findByText("The note is limited to 2000 characters.")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: /Note/ })).toBeInvalid();
    await user.keyboard("{Backspace}");
    await waitFor(() => expect(screen.queryByText("The note is limited to 2000 characters.")).not.toBeInTheDocument());
  });

  test("the counter is a polite live region that speaks only close to the limit", async () => {
    const user = userEvent.setup();
    setup();
    const live = () => document.querySelector('[aria-live="polite"]') as HTMLElement;
    await fill(user, { note: "x".repeat(1799) });
    expect(live().textContent).toBe("");
    await user.keyboard("y");
    expect(live().textContent).toBe("1800 / 2000 characters");
    await user.keyboard("{Backspace}");
    expect(live().textContent).toBe("");
  });

  test("a failed validation moves focus to the first invalid field, in reading order", async () => {
    const user = userEvent.setup();
    setup();
    await submit(user);
    expect(screen.getByRole("radio", { name: /^Passes/ })).toHaveFocus();
    await user.click(screen.getByRole("radio", { name: /^Passes/ }));
    await submit(user);
    expect(screen.getByRole("textbox", { name: /Note/ })).toHaveFocus();
    await user.click(screen.getByRole("textbox", { name: /Note/ }));
    await user.paste("ok");
    await user.click(screen.getByRole("textbox", { name: /Evidence link/ }));
    await user.paste("http://a.example");
    await submit(user);
    expect(screen.getByRole("textbox", { name: /Evidence link/ })).toHaveFocus();
  });

  test("editing a field after a refusal clears the refusal's alert", async () => {
    const user = userEvent.setup();
    setup({ post: () => jsonResponse(409, { title: "x", status: 409 }) });
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    await user.click(screen.getByRole("textbox", { name: /Note/ }));
    await user.paste("!");
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
  });

  test("after a success the history is not refetched into the closing dialog", async () => {
    const user = userEvent.setup();
    const ok = setup();
    await screen.findByText("No earlier reviews.");
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    await waitFor(() => expect(ok.onClose).toHaveBeenCalled());
    await waitFor(() => expect(ok.invalidate).toHaveBeenCalledTimes(3));
    expect(historyReads(ok.fetchMock)).toHaveLength(1);
  });

  test("after a refusal the open dialog's history is refetched", async () => {
    const user = userEvent.setup();
    const refused = setup({ post: () => jsonResponse(409, { title: "x", status: 409 }) });
    await screen.findByText("No earlier reviews.");
    await fill(user, { verdict: "Passes", note: "ok" });
    await submit(user);
    await screen.findByRole("alert");
    await waitFor(() => expect(historyReads(refused.fetchMock)).toHaveLength(2));
  });
});

/** The GETs of the attestation history made so far. */
function historyReads(fetchMock: ReturnType<typeof setup>["fetchMock"]) {
  return fetchMock.mock.calls.filter((call) => (call[1] as RequestInit | undefined)?.method === undefined && String(call[0]).startsWith(ATTEST));
}
