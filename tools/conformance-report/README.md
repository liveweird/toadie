# Conformance report kit

Report the result of one ADR check to Toadie from CI. The kit is a POSIX `sh` script (`report.sh`, needs only `curl`) and a
composite GitHub Action (`action.yml`) that wraps it. It has no other dependency.

Toadie records which entities an ADR rule applies to. A runner (your CI) checks them and reports PASS, FAIL, NOT_APPLICABLE or ERROR. Toadie
turns the newest results into a status per entity. The runner API is described in `.claude/docs/conformance.md`.

> **An evidence link is visible to every Toadie user and to Hammurabi — never put a secret or pre-signed URL in it.**
> The same goes for the message and for the repository address.

## 1. Mint a Report key

1. Sign in to Toadie as an ADMIN and open the **Integration clients** page.
2. Create a client with the scope **Report**. Use ONE client per runner, so a result is attributable and the runner can be revoked.
3. Copy the key. **It is shown once.** Store it as a CI secret (for GitHub: `TOADIE_CONFORMANCE_KEY`) and read
   "Keeping the key safe" below before you wire it into a pipeline.
4. Bind the key. Since 2.45.0 an administrator names the check ids the key may poll and report: on the same page, fill
   **Check ids** for the Report client (Integration clients, Report scope; 1 to 50 ids). A key created earlier is
   **Unrestricted** until it is bound. A bound key gets a `403` for any other check id, on the due poll and on a result alike.
5. If the runner leaks or retires, revoke the client on the same page. Its stored results stay in force until a fresher result
   arrives or the freshness window passes.

The conformance API must be on (`CONFORMANCE_ENABLED=true` with `INTEGRATION_ENABLED=true`). Otherwise every call is a `404`.

## 2. Use the script

```sh
# In CI the key comes from the secret store. At a terminal, read it without echo and without shell history
# (bash or zsh); never type `export TOADIE_CONFORMANCE_KEY=...` or pass it as an argument.
read -rs TOADIE_CONFORMANCE_KEY && export TOADIE_CONFORMANCE_KEY
export TOADIE_URL=https://toadie.example.com

tools/conformance-report/report.sh \
  --rule ADR-0042 --check archunit-constructor-injection \
  --repository https://github.com/acme/payments-api \
  --verdict pass \
  --evidence "$RUN_URL"
```

Name the entity by exactly one of: its Toadie id (`--entity-id`), its repository address (`--repository`) or its identity
(`--blueprint` with `--identifier`). **Prefer the id when you know it**: the due-work answer (`GET /integration/conformance/v1/due`)
lists every due entity's `id`, and the id survives a rename of the entity and a change of its repository address, which the
other two forms do not (a repository address is matched as of the last reconciliation, and any signed-in user can set it on
another entity). The script refuses two forms together.

| Option | Meaning |
|---|---|
| `--rule` | The rule key, such as `ADR-0042`. |
| `--check` | The check id in force for the entity (the rule's, or its override's). A different one is `MODE_MISMATCH`. |
| `--entity-id` | Toadie's id of the entity (the `entity.id` of the due-work answer): digits only, no leading zero, 1 to 2147483647. |
| `--repository` | The entity's repository address. |
| `--blueprint`, `--identifier` | The entity's identity. |
| `--verdict` | `pass`, `fail`, `not-applicable` or `error` (any case; `not_applicable` also works). Use `not-applicable` when the check does not apply to the asset, such as a web-coverage check on a repository with no web module, and say why in `--message`: it is not a waiver, and it goes stale after the rule's freshness window so the asset is checked again. Use `error` when the check could not run. |
| `--evidence` | An absolute `https` link, 2000 characters at most, no credentials. Optional. |
| `--message` | One line of plain text, 500 characters at most. Optional. |
| `--run-id` | Identifies the run. Defaults to `GITHUB_RUN_ID-GITHUB_RUN_ATTEMPT` on GitHub Actions and to `CI_PIPELINE_ID-CI_JOB_ID` on GitLab CI. Required elsewhere. |
| `--checked-at` | Epoch milliseconds of the check. Defaults to now. |
| `--url` | The Toadie base URL. Defaults to `TOADIE_URL`. |

The URL must be `https://`. Plain `http://` is accepted only for `localhost` and `127.0.0.1`, for a local stack. Redirects are
never followed. The key is read only from `TOADIE_CONFORMANCE_KEY`. It is never printed and never put in a process argument:
the script hands it to `curl` on stdin. A key with a quote, a backslash, whitespace, a control character or a non-ASCII
character is refused, and so is an option given twice.

The script prints one line, for example `ADR-0042 archunit-constructor-injection: ACCEPTED`. A refused row also prints Toadie's
one-sentence reason.

### Statuses and exit codes

| Status | Meaning | Exit |
|---|---|---|
| `ACCEPTED` | Stored as the newest result of the entity's record. | 0 |
| `DUPLICATE` | This key already stored this run id for the record. Nothing new was stored. | 0 |
| `NOT_IN_SCOPE` | The entity is not in the rule's scope (as of the last reconciliation). | 0 |
| `RULE_NOT_ACTIVE` | The rule is not `ACTIVE`. | 0 |
| `INVALID` | A bound was broken; the reason is printed. | 2 |
| `UNKNOWN_RULE` | The rule was never pushed. Only a key without bound check ids gets it (since Toadie 2.90.0). | 2 |
| `UNKNOWN_ENTITY` | No active entity matches. | 2 |
| `AMBIGUOUS_ENTITY` | More than one entity matches the repository address. | 2 |
| `MODE_MISMATCH` | The rule is manual for this entity, or the check id is not the one in force for it (the rule's, or its override's). With a key bound to check ids, since Toadie 2.90.0: also any rule that does not use the check, a mistyped rule key included. | 2 |

| Exit | Meaning |
|---|---|
| 0 | Stored, or not applicable. |
| 2 | The row was refused. Fix the rule, the check, the entity or the data. |
| 3 | Misconfiguration: a bad or missing argument, URL or key, a repeated option, or HTTP 400, 401, 403, 404 or 413. |
| 4 | Transport or server trouble: a curl failure, HTTP 408, 429 (the `Retry-After` is printed) or 5xx, or an answer the script cannot read. Retrying is safe. |

`--help` prints the usage and exits 0.

## 3. Keeping the key safe

An unbound Report key can report a result for ANY automated rule (a bound one only for its check ids), so treat it like a deploy
credential.

- **Report only from the default branch.** Run the report from a `push` to the default branch or from a `schedule`, never from
  `pull_request_target` and never on a fork's pull request. A branch or pull-request run would also report the verdict of
  unmerged code against the default branch's entity, which is wrong for the record in any case.
- **Keep the key away from code under test.** Put the report in its OWN job that has the key and takes the check's verdict from
  `needs.<job>.outputs`. The job that builds and runs the repository's code (the check job) never receives the key.
- **Restrict the secret.** On GitHub keep the key in an Environment that only the default branch may deploy to. On GitLab use a
  Protected and Masked CI/CD variable.
- **One key per runner**, so a leak is revoked on Integration clients without touching the others.

## 4. GitHub Actions

Two jobs: the check runs the repository's code and has no key; the report holds the key and only reads the verdict.

```yaml
on:
  push:
    branches: [main]        # the default branch
  schedule:
    - cron: "0 5 * * *"

jobs:
  check:
    runs-on: ubuntu-latest
    permissions: { contents: read }
    outputs:
      verdict: ${{ steps.verdict.outputs.verdict }}
    steps:
      - uses: actions/checkout@v4
      - name: Compile
        id: build
        run: ./gradlew testClasses
        continue-on-error: true
      - name: Run the architecture check
        id: check
        if: steps.build.outcome == 'success'
        run: ./gradlew archTest
        continue-on-error: true
      - name: Map the outcome to a verdict
        id: verdict
        env:
          BUILD: ${{ steps.build.outcome }}
          CHECK: ${{ steps.check.outcome }}
        run: |
          if [ "$BUILD" != success ]; then verdict=error      # the check could not run
          elif [ "$CHECK" = success ]; then verdict=pass
          elif [ "$CHECK" = failure ]; then verdict=fail      # the tests ran and failed
          else verdict=error; fi
          echo "verdict=$verdict" >> "$GITHUB_OUTPUT"

  report:
    needs: check
    if: ${{ !cancelled() }}
    runs-on: ubuntu-latest
    environment: toadie-conformance   # holds TOADIE_CONFORMANCE_KEY, restricted to the default branch
    steps:
      - uses: <owner>/toadie/tools/conformance-report@<ref>
        with:
          url: https://toadie.example.com
          key: ${{ secrets.TOADIE_CONFORMANCE_KEY }}
          rule: ADR-0042
          check: archunit-constructor-injection
          verdict: ${{ needs.check.outputs.verdict || 'error' }}
```

The action defaults `repository` to this repository's URL and `evidence` to the workflow run's URL. Give `entity-id` (preferred
when you know it), or `blueprint` and `identifier`, instead of the repository to name the entity another way; any of them
replaces the repository default, including a `repository` you set explicitly (the action cannot tell it from the default, so it
never refuses the pair the way the script does). Every input goes to the script through the
environment, never into the shell text. Pin `<ref>` to a tag or a commit.

The action runs the script with `sh`, so it needs a Linux or macOS runner: Windows runners are not supported. The repository
that holds the action must be readable by the consuming workflow (a private repository has to allow access from other
repositories in its Actions settings).

The run id defaults to the workflow run and attempt. Re-running a job (a new attempt) reports a NEW result; only invoking the
action twice within the same attempt answers `DUPLICATE`. Give `run-id` to override it.

## 5. See what is due

A runner can ask which entities need a check. The key stays out of the arguments here too, and `curl` reads its configuration
(and so the key) from stdin only:

```sh
printf 'header = "Authorization: Bearer %s"\n' "$TOADIE_CONFORMANCE_KEY" |
  curl -q --config - --proto =https --max-time 30 --silent --show-error \
    "$TOADIE_URL/integration/conformance/v1/due?checkId=archunit-constructor-injection&limit=100"
```

The answer lists `{rule, entity: {id, blueprint, identifier, repository}, reason}`. `reason` is the status that makes the
record due (`UNKNOWN`, `ADOPTING`, `STALE`) or `RECHECK` when a person asked for a new check. Toadie never calls your runner:
polling is how a check is triggered. For a local `http` stack use `--proto =https,http --noproxy localhost,127.0.0.1`.

## 6. Limits and rules

The exact bounds (batch size, row budgets, how old or how far ahead a `checkedAt` may be, what `DUPLICATE` and repository
matching mean in detail) live in `.claude/docs/conformance.md`, which is authoritative; they can change between releases. In
short:

- This script sends one row per request. Each Report key has a row budget per minute and per day, and a batch over the rest is
  refused whole with `429` and `Retry-After`.
- Repeating a report with the same key and run id is safe: it stores nothing the second time.
- The repository address is normalised and matched against the entities' repository property as of the last reconciliation, so
  a new or changed address can need a few minutes. The HTTPS, `http://`, `ssh://` and `git@host:path` spellings of one repository
  are one address (Toadie folds them to `https://host/path`), so the form your runner knows is the form to report.
- An `ERROR` verdict never makes an entity Compliant, Non-compliant or Not applicable and never replaces an older decisive result (Pass, Fail or Not applicable).
- A `not-applicable` verdict makes the entity Not applicable, also inside the rule's grace period, until the freshness window passes (then it is Stale and due again). A person cannot attest it: attestations stay pass or fail.
- **An evidence link, a message and a repository address are visible to every Toadie user and to Hammurabi: never put a secret
  or a pre-signed URL in them.**
