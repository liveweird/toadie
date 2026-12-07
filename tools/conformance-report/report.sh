#!/bin/sh
# Report ONE ADR conformance check result to Toadie (POST /integration/conformance/v1/results).
# POSIX sh plus curl only: no jq, no bash-isms. The key is read from TOADIE_CONFORMANCE_KEY and is
# never printed and never placed in a process argument (it reaches curl on stdin, as a config line).
# Run `report.sh --help` for usage and the exit codes.
set +x
set -eu
# No core dump (it could hold the key), and byte-wise character checks: non-ASCII is refused like any
# other character outside printable ASCII.
# shellcheck disable=SC3045 # ulimit -c is not POSIX but every sh in use has it; a refusal is ignored
ulimit -c 0 2>/dev/null || :
LC_ALL=C
export LC_ALL

usage() {
  cat <<'EOF'
Usage:
  report.sh --rule ADR-0042 --check CHECK_ID \
            (--entity-id ID | --repository URL | --blueprint BLUEPRINT --identifier IDENTIFIER) \
            --verdict pass|fail|not-applicable|error \
            [--evidence URL] [--message TEXT] [--run-id ID] [--checked-at EPOCH_MS] [--url TOADIE_URL]

Reports one check result to Toadie. Environment:
  TOADIE_CONFORMANCE_KEY  the `report` scope key (required; never echoed, never an argument)
  TOADIE_URL              the Toadie base URL, when --url is not given (https only;
                          http only for localhost and 127.0.0.1)

Name the entity by exactly one form. --entity-id is Toadie's id of the entity (the `entity.id` of the due-work
answer): it survives a rename and a change of repository address, so prefer it when you know it.
--run-id defaults to GITHUB_RUN_ID-GITHUB_RUN_ATTEMPT on GitHub Actions and to
CI_PIPELINE_ID-CI_JOB_ID on GitLab CI; elsewhere it is required. A retry reuses it.
--checked-at defaults to now (epoch milliseconds).
Use not-applicable when the check does not apply to the asset (for example a web-coverage check on a repository with
no web module) and say why in --message; it is not a waiver and it goes stale after the rule's freshness window.
The evidence link is shown to every Toadie user and to Hammurabi: never put a secret in it.

Exit codes:
  0  stored or not applicable: ACCEPTED, DUPLICATE, NOT_IN_SCOPE, RULE_NOT_ACTIVE
  2  the row was refused: INVALID, UNKNOWN_RULE, UNKNOWN_ENTITY, AMBIGUOUS_ENTITY, MODE_MISMATCH
  3  misconfiguration: bad or missing arguments or key, a repeated option, HTTP 400, 401, 403, 404 or 413
  4  transport or server trouble: curl failure, HTTP 408, 429 (Retry-After is printed), 5xx,
     an answer that cannot be read
EOF
}

die3() {
  printf 'report.sh: %s\n' "$1" >&2
  exit 3
}

# A value that is printed or sent: printable ASCII only (no control character, a newline included, no DEL,
# no byte above 0x7e).
require_clean() {
  _name=$1
  _value=$2
  _plain=$(printf '%s' "$_value" | LC_ALL=C tr -cd '[:print:]')
  [ "$_plain" = "$_value" ] || die3 "$_name contains a character outside printable ASCII"
}

# JSON string escaping for a value that has already passed require_clean (one line).
json_escape() {
  printf '%s' "$1" | LC_ALL=C sed 's/\\/\\\\/g; s/"/\\"/g'
}

rule=
check=
repository=
blueprint=
identifier=
entity_id=
verdict=
evidence=
message=
run_id=
checked_at=
base_url=${TOADIE_URL:-}
seen=

while [ $# -gt 0 ]; do
  case $1 in
    --help | -h)
      usage
      exit 0
      ;;
    --rule | --check | --repository | --blueprint | --identifier | --entity-id | --verdict | --evidence | --message | --run-id | --checked-at | --url)
      [ $# -ge 2 ] || die3 "$1 needs a value"
      case " $seen " in
        *" $1 "*) die3 "$1 is given more than once" ;;
      esac
      seen="$seen $1"
      case $1 in
        --rule) rule=$2 ;;
        --check) check=$2 ;;
        --repository) repository=$2 ;;
        --blueprint) blueprint=$2 ;;
        --identifier) identifier=$2 ;;
        --entity-id) entity_id=$2 ;;
        --verdict) verdict=$2 ;;
        --evidence) evidence=$2 ;;
        --message) message=$2 ;;
        --run-id) run_id=$2 ;;
        --checked-at) checked_at=$2 ;;
        --url) base_url=$2 ;;
      esac
      shift 2
      ;;
    *) die3 "unknown argument: $1 (try --help)" ;;
  esac
done

# --- arguments ---------------------------------------------------------------------------------
[ -n "$rule" ] || die3 "--rule is required"
[ -n "$check" ] || die3 "--check is required"
[ -n "$verdict" ] || die3 "--verdict is required"
_forms=0
[ -z "$repository" ] || _forms=$((_forms + 1))
[ -z "$blueprint" ] && [ -z "$identifier" ] || _forms=$((_forms + 1))
[ -z "$entity_id" ] || _forms=$((_forms + 1))
[ "$_forms" -le 1 ] || die3 "give exactly one of --entity-id, --repository, or --blueprint together with --identifier"
if [ "$_forms" -eq 0 ]; then
  die3 "give --entity-id, --repository, or --blueprint together with --identifier"
fi
if [ -z "$repository" ] && [ -z "$entity_id" ]; then
  [ -n "$blueprint" ] && [ -n "$identifier" ] || die3 "give --repository, or --blueprint together with --identifier"
fi

# Any case, and the hyphen of not-applicable is the contract's underscore (NOT_APPLICABLE).
verdict=$(printf '%s' "$verdict" | tr '[:lower:]-' '[:upper:]_')
case $verdict in
  PASS | FAIL | NOT_APPLICABLE | ERROR) ;;
  *) die3 "--verdict must be pass, fail, not-applicable or error" ;;
esac

for pair in "rule:$rule" "check:$check" "repository:$repository" "blueprint:$blueprint" "identifier:$identifier" "entity-id:$entity_id" \
  "evidence:$evidence" "message:$message" "run-id:$run_id" "checked-at:$checked_at" "url:$base_url"; do
  require_clean "--${pair%%:*}" "${pair#*:}"
done

# Toadie's entity id: digits only, no leading zero, at most 2147483647 (the server refuses anything else as INVALID).
if [ -n "$entity_id" ]; then
  case $entity_id in
    0* | *[!0-9]*) die3 "--entity-id must be an integer from 1 to 2147483647 (digits only, no leading zero)" ;;
  esac
  [ "${#entity_id}" -le 10 ] && [ "$entity_id" -le 2147483647 ] || die3 "--entity-id must be an integer from 1 to 2147483647"
fi

if [ -z "$run_id" ]; then
  if [ -n "${GITHUB_RUN_ID:-}" ]; then
    run_id="${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT:-1}"
  elif [ -n "${CI_PIPELINE_ID:-}" ]; then
    run_id="${CI_PIPELINE_ID}-${CI_JOB_ID:-0}"
  else
    die3 "--run-id is required outside GitHub Actions and GitLab CI"
  fi
fi
case $run_id in
  '' | *[![:graph:]]*) die3 "the run id must be printable ASCII without whitespace" ;;
esac
[ "${#run_id}" -le 128 ] || die3 "the run id is longer than 128 characters"

if [ -z "$checked_at" ]; then
  checked_at=$(($(date +%s) * 1000))
fi
case $checked_at in
  0) ;;
  '' | 0* | *[!0-9]*) die3 "--checked-at must be epoch milliseconds (digits only, no leading zero)" ;;
esac

# --- base URL: https, or http for a local stack; no userinfo, query or fragment -------------------
[ -n "$base_url" ] || die3 "the Toadie URL is required (--url or TOADIE_URL)"
case $base_url in
  *[![:graph:]]* | *'@'* | *'?'* | *'#'* | *'"'* | *\\*) die3 "the Toadie URL must not hold whitespace, credentials, a query or a fragment" ;;
esac
case $base_url in
  https://?*) ;;
  http://?*)
    _rest=${base_url#http://}
    _authority=${_rest%%/*}
    case $_authority in
      localhost | 127.0.0.1) ;;
      localhost:* | 127.0.0.1:*)
        case ${_authority#*:} in
          '' | *[!0-9]*) die3 "the Toadie URL has a bad port" ;;
        esac
        ;;
      *) die3 "plain http is accepted for localhost and 127.0.0.1 only" ;;
    esac
    ;;
  *) die3 "the Toadie URL must start with https://" ;;
esac
while :; do
  case $base_url in
    */) base_url=${base_url%/} ;;
    *) break ;;
  esac
done

# curl may speak only the scheme of the URL it was given: https for an https address (a defence in depth beside the
# "no redirects" rule), https or http for the localhost-only plain-http case.
case $base_url in
  https://*) curl_proto='=https' ;;
  *) curl_proto='=https,http' ;;
esac

# --- the key: from the environment only, checked without ever printing it -------------------------
[ -n "${TOADIE_CONFORMANCE_KEY:-}" ] || die3 "TOADIE_CONFORMANCE_KEY is not set"
case $TOADIE_CONFORMANCE_KEY in
  *[![:graph:]]* | *'"'* | *\\*) die3 "TOADIE_CONFORMANCE_KEY holds a character that is not allowed in a key" ;;
esac

# --- the body ---------------------------------------------------------------------------------------
umask 077
work=$(mktemp -d "${TMPDIR:-/tmp}/toadie-report.XXXXXX") || die3 "cannot create a temporary directory"
trap 'rm -rf "$work"' EXIT
trap 'exit 4' HUP INT TERM
body="$work/body.json"
answer="$work/answer.json"
headers="$work/headers.txt"
errors="$work/curl.err"

if [ -n "$entity_id" ]; then
  entity="{\"id\":$entity_id}"
elif [ -n "$repository" ]; then
  entity="{\"repository\":\"$(json_escape "$repository")\"}"
else
  entity="{\"blueprint\":\"$(json_escape "$blueprint")\",\"identifier\":\"$(json_escape "$identifier")\"}"
fi
row="{\"rule\":\"$(json_escape "$rule")\",\"checkId\":\"$(json_escape "$check")\",\"entity\":$entity,\"verdict\":\"$verdict\",\"checkedAt\":$checked_at"
if [ -n "$evidence" ]; then
  row="$row,\"evidenceUrl\":\"$(json_escape "$evidence")\""
fi
if [ -n "$message" ]; then
  row="$row,\"message\":\"$(json_escape "$message")\""
fi
printf '{"runId":"%s","results":[%s}]}\n' "$(json_escape "$run_id")" "$row" >"$body"

# --- the request: the key travels on stdin as a curl config line, never in an argument ---------------
status_code=$(
  printf 'header = "Authorization: Bearer %s"\n' "$TOADIE_CONFORMANCE_KEY" |
    (
      unset TOADIE_CONFORMANCE_KEY
      curl -q --config - --silent --show-error --globoff \
        --proto "$curl_proto" --max-time 30 --max-filesize 1048576 \
        --noproxy localhost,127.0.0.1 \
        --request POST \
        --header 'Content-Type: application/json' \
        --header 'Accept: application/json' \
        --data-binary "@$body" \
        --dump-header "$headers" \
        --output "$answer" \
        --write-out '%{http_code}' \
        "$base_url/integration/conformance/v1/results" 2>"$errors"
    )
) || {
  curl_exit=$?
  printf 'report.sh: the request failed (curl exit %s)' "$curl_exit" >&2
  first_line=$(head -n 1 "$errors" 2>/dev/null | LC_ALL=C tr -cd '[:print:]' || true)
  [ -z "$first_line" ] || printf ': %s' "$first_line" >&2
  printf '\n' >&2
  exit 4
}

# The one-line, printable view of the answer (never printed whole).
# (curl writes no file for an empty body, so a missing one is read as an empty answer, silently.)
flat=
if [ -f "$answer" ]; then
  flat=$(tr -d '\r\n' <"$answer" | tr -cd '[:print:]' || true)
fi

problem_detail() {
  printf '%s' "$flat" | sed -n 's/.*"detail":"\([^"\\]*\(\\.[^"\\]*\)*\)".*/\1/p' | sed 's/\\"/"/g; s/\\\\/\\/g'
}

case $status_code in
  200) ;;
  400 | 401 | 403 | 404 | 413)
    printf 'report.sh: Toadie answered HTTP %s' "$status_code" >&2
    case $status_code in
      413) printf ' (the request is too large)' >&2 ;;
      401) printf ' (the key is missing, unknown or revoked)' >&2 ;;
      403) printf ' (the key is not a report-scope key)' >&2 ;;
      404) printf ' (the URL is wrong, or conformance is not enabled)' >&2 ;;
    esac
    detail=$(problem_detail)
    [ -z "$detail" ] || printf ': %s' "$detail" >&2
    printf '\n' >&2
    exit 3
    ;;
  408 | 429 | 5??)
    printf 'report.sh: Toadie answered HTTP %s' "$status_code" >&2
    retry_after=$(sed -n 's/^[Rr][Ee][Tt][Rr][Yy]-[Aa][Ff][Tt][Ee][Rr]:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$headers" 2>/dev/null | head -n 1)
    [ -z "$retry_after" ] || printf ' (Retry-After: %s seconds)' "$retry_after" >&2
    printf '\n' >&2
    exit 4
    ;;
  *)
    printf 'report.sh: unexpected HTTP status %s\n' "$status_code" >&2
    exit 4
    ;;
esac

status=$(printf '%s' "$flat" | sed -n 's/.*"status":"\([A-Z_][A-Z_]*\)".*/\1/p')
if [ -z "$status" ]; then
  printf 'report.sh: the answer could not be read\n' >&2
  exit 4
fi
detail=$(problem_detail)

if [ -n "$detail" ]; then
  printf '%s %s: %s (%s)\n' "$rule" "$check" "$status" "$detail"
else
  printf '%s %s: %s\n' "$rule" "$check" "$status"
fi

case $status in
  ACCEPTED | DUPLICATE | NOT_IN_SCOPE | RULE_NOT_ACTIVE) exit 0 ;;
  INVALID | UNKNOWN_RULE | UNKNOWN_ENTITY | AMBIGUOUS_ENTITY | MODE_MISMATCH) exit 2 ;;
  *)
    printf 'report.sh: unknown status %s\n' "$status" >&2
    exit 4
    ;;
esac
