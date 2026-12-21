import { execFileSync, spawn, spawnSync } from "node:child_process";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { fileURLToPath } from "node:url";
import { delimiter, dirname, join, resolve } from "node:path";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { parse } from "yaml";
import { lockfiles } from "./repoLockfiles.js";

// Read repository configuration as test data without exposing it through Vite's dev server.
const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../../..");
const composeSource = readFileSync(resolve(repoRoot, "docker-compose.yaml"), "utf8");
const ssoOverlaySource = readFileSync(resolve(repoRoot, "e2e/compose.sso.yaml"), "utf8");
const ciSource = readFileSync(resolve(repoRoot, ".github/workflows/ci.yml"), "utf8");
const imageCheckPath = resolve(repoRoot, ".github/scripts/image-check.sh");
const imageCheckSource = readFileSync(imageCheckPath, "utf8");
const e2eSource = readFileSync(resolve(repoRoot, ".github/workflows/e2e.yml"), "utf8");
const toolchainSource = readFileSync(resolve(repoRoot, "mise.toml"), "utf8");
const dockerfileSource = readFileSync(resolve(repoRoot, "Dockerfile"), "utf8");
const dependabotSource = readFileSync(resolve(repoRoot, ".github/dependabot.yml"), "utf8");
const appDeploymentSource = readFileSync(resolve(repoRoot, "k8s/app-deployment.yaml"), "utf8");
const applicationYamlSource = readFileSync(resolve(repoRoot, "server/src/main/resources/application.yaml"), "utf8");
const openTelemetrySource = readFileSync(resolve(repoRoot, "core/src/commonMain/kotlin/OpenTelemetry.kt"), "utf8");
const postgresDeploymentSource = readFileSync(resolve(repoRoot, "k8s/postgres-deployment.yaml"), "utf8");
const fixupWorkflowSource = readFileSync(resolve(repoRoot, ".github/workflows/dependabot-gradle-fixup.yml"), "utf8");
const viteConfigSource = readFileSync(resolve(repoRoot, "web/vite.config.ts"), "utf8");
const fixupValidatorPath = resolve(repoRoot, ".github/scripts/gradle-fixup-validate.mjs");
const fixupCliPath = resolve(repoRoot, ".github/scripts/dependabot-gradle-fixup.sh");

// Whole whitespace-delimited tokens of a text (quotes stripped): a plain substring check would let
// "gradle.lockfile" hide inside "settings-gradle.lockfile".
const tokens = (text) => new Set(text.split(/\s+/).map((token) => token.replace(/^["']|["']$/g, "")));

// A runtime tag follows the toolchain tag ("21.0.12_8" or the respin "21.0.12.1_1") when it is the
// same feature/update line, optionally as a respin ("21.0.12.N_M"); a different update (21.0.13_9)
// must fail.
function runtimeFollowsToolchain(runtimeTag, toolchainTag) {
  const base = toolchainTag.split("_")[0].split(".").slice(0, 3).join(".");
  return new RegExp(`^${base.replaceAll(".", "\\.")}(\\.\\d+)?_\\d+$`).test(runtimeTag);
}

// One Temurin build has three spellings. mise.toml names it like Adoptium's release ("21.0.13+9.0.LTS",
// a respin "21.0.13.1+2.0.LTS"); setup-java needs Adoptium's SEMVER, which folds a respin into the build
// number — "21.0.12+101.0.LTS" for 21.0.12.1+1 (patch*100+build) but "21.0.13+100000002.0.LTS" for
// 21.0.13.1+2 (patch*100000000+build): Adoptium changed the encoding between the two respins, so both
// are decoded; and Docker Hub's eclipse-temurin tag spells it "21.0.13.1_2" (underscore, suffix dropped).
function temurinBuildOf(version) {
  const [, update, respin, build] = version.match(/^(\d+\.\d+\.\d+)(?:\.(\d+))?\+(\d+)\.\d+\.LTS$/) ?? [];
  if (!update) throw new Error(`unrecognised Temurin version ${version}`);
  const number = Number(build);
  if (respin !== undefined) return { update, respin: Number(respin), build: number };
  if (number >= 100_000_000) return { update, respin: Math.floor(number / 100_000_000), build: number % 100_000_000 };
  if (number >= 100) return { update, respin: Math.floor(number / 100), build: number % 100 };
  return { update, respin: 0, build: number };
}

function dockerTagOf(version) {
  const { update, respin, build } = temurinBuildOf(version);
  return respin > 0 ? `${update}.${respin}_${build}` : `${update}_${build}`;
}

describe("deployment and verification safety defaults", () => {
  it("uses the full Temurin version from the local toolchain in CI", () => {
    const ci = parse(ciSource);
    const javaSetup = ci.jobs.backend.steps.find((step) => step.uses?.startsWith("actions/setup-java@"));
    const localVersion = toolchainSource.match(/^java = "temurin-([^"]+)"$/m)?.[1];
    expect(localVersion).toBeTruthy();
    expect(javaSetup.with.distribution).toBe("temurin");
    // The SAME build, each in its own spelling (CI takes Adoptium semver, mise its release name).
    expect(temurinBuildOf(javaSetup.with["java-version"])).toEqual(temurinBuildOf(localVersion));
  });

  it("publishes every demo service on loopback, never on the LAN", () => {
    const compose = parse(composeSource);
    const ports = Object.values(compose.services).flatMap((service) => service.ports ?? []);
    expect(ports).toHaveLength(3);
    for (const port of ports) expect(port).toMatch(/^127\.0\.0\.1:\d+:\d+$/);
  });

  it("runs every quality gate on pushes, pull requests, and merge queues", () => {
    const ci = parse(ciSource);
    for (const event of ["push", "pull_request", "merge_group"]) {
      expect(ci.on).toHaveProperty(event, null); // no path/branch skips on a required gate
    }
    expect(ci.permissions).toEqual({ contents: "read" });
    expect(ci.jobs["quality-gate"].needs).toEqual(["backend", "frontend", "gradle-vulnerability-scan", "image", "e2e"]);
    expect(ci.jobs["quality-gate"].if).toBe("${{ always() }}");
    const gate = ci.jobs["quality-gate"].steps?.[0].run;
    for (const job of ["BACKEND", "FRONTEND", "GRADLE_SCAN", "IMAGE", "E2E"]) expect(gate).toContain(`test "$${job}" = success`);
    expect(ci.jobs.e2e.uses).toBe("./.github/workflows/e2e.yml");
  });

  it("keeps backend, frontend, and contract checks in the automatic workflow", () => {
    const ci = parse(ciSource);
    const backend = ci.jobs.backend.steps?.map((step) => step.run ?? "").join("\n");
    const frontend = ci.jobs.frontend.steps?.map((step) => step.run ?? "").join("\n");
    expect(backend).toContain("./gradlew build :server:koverXmlReport");
    // Strict dependency verification: a missing or mismatched artifact checksum fails the build.
    expect(backend).toContain("--dependency-verification strict");
    expect(backend).toContain("git diff --exit-code -- gradle/verification-metadata.xml");
    for (const script of ["lint:api", "check:api", "build", "lint", "knip", "test:coverage"]) {
      expect(frontend).toContain(`npm run ${script}`);
    }
  });

  it("scans every Gradle lockfile for HIGH/CRITICAL advisories with a digest-pinned Trivy", () => {
    const ci = parse(ciSource);
    const scan = ci.jobs["gradle-vulnerability-scan"].steps.map((step) => step.run ?? "").join("\n");
    expect(scan).toMatch(/ghcr\.io\/aquasecurity\/trivy:[\d.]+@sha256:[0-9a-f]{64}/);
    expect(scan).toContain('row[0] in ("HIGH", "CRITICAL")');
    expect(scan).toContain("Lockfiles missing from the scan");
    expect(existsSync(resolve(repoRoot, "gradle/verification-metadata.xml"))).toBe(true);

    // A lockfile is only covered when it appears as a WHOLE whitespace-delimited token (`tokens`). The
    // lockfiles are globbed from the repository, so a newly added one is demanded automatically.
    const copied = tokens(scan.split("\n").filter((line) => line.trim().startsWith("cp ")).join("\n"));
    const backend = ci.jobs.backend.steps.map((step) => step.run ?? "").find((run) => run.includes("git diff --exit-code"));
    const tripwire = tokens(backend ?? "");
    const dockerCopies = tokens(dockerfileSource.split("\n").filter((line) => line.startsWith("COPY ")).join("\n"));
    const locks = lockfiles(repoRoot);
    expect(locks).toContain("gradle.lockfile");
    expect(locks).toContain("server/buildscript-gradle.lockfile");
    for (const lock of locks) {
      expect(copied, `Trivy cp lines miss ${lock}`).toContain(lock);
      expect(tripwire, `CI git diff list misses ${lock}`).toContain(lock);
      expect(dockerCopies, `Dockerfile COPY lines miss ${lock}`).toContain(lock);
    }
    expect(tripwire).toContain("gradle/verification-metadata.xml");
  });

  it("publishes one anubis-reports artifact outside the Quality gate", () => {
    const ci = parse(ciSource);
    const job = ci.jobs["anubis-reports"];
    expect(job.needs).toEqual(["backend", "frontend"]);
    expect(job.if).toBe("${{ !cancelled() }}");
    expect(ci.jobs["quality-gate"].needs).not.toContain("anubis-reports");
    const merge = job.steps.find((step) => step.uses?.startsWith("actions/upload-artifact/merge@"));
    expect(merge.with).toMatchObject({ name: "anubis-reports", pattern: "anubis-reports-*", "retention-days": 14 });
    const halves = ["backend", "frontend"].map((name) =>
      ci.jobs[name].steps.find((step) => step.with?.name === `anubis-reports-${name}`),
    );
    for (const half of halves) expect(half.if).toBe("${{ !cancelled() }}");
    expect(halves[0].with.path).toContain("server/build/reports/kover/report.xml");
    expect(halves[0].with.path).toContain("server/build/test-results/**/*.xml");
    expect(halves[1].with.path).toBe("web/coverage/coverage-summary.json");
    expect(viteConfigSource).toMatch(/reporter:\s*\[[^\]]*'json-summary'/);
  });

  it("pulls the test PostgreSQL image before the backend build, so no test is charged the download", () => {
    const testImage = readFileSync(resolve(repoRoot, "server/src/test/kotlin/PostgresTestSupport.kt"), "utf8")
      .match(/const val IMAGE = "([^"]+)"/)[1];
    const steps = parse(ciSource).jobs.backend.steps;
    const pull = steps.findIndex((step) => step.run === `docker pull ${testImage}`);
    const build = steps.findIndex((step) => step.run?.startsWith("./gradlew build"));
    expect(pull).toBeGreaterThanOrEqual(0);
    expect(pull).toBeLessThan(build);
  });

  it("builds both architectures and scans the image OS layer on every run", () => {
    const ci = parse(ciSource);
    const image = ci.jobs.image;
    expect(image.name).toBe("Container image");
    expect(image["timeout-minutes"]).toBe(30);
    expect(image.if).toBeUndefined(); // every event, like the other gate jobs
    expect(image.steps.some((step) => step.run === "bash .github/scripts/image-check.sh")).toBe(true);
    const checkout = image.steps.find((step) => step.uses?.startsWith("actions/checkout@"));
    expect(checkout.with["persist-credentials"]).toBe(false);
    const upload = image.steps.find((step) => step.uses?.startsWith("actions/upload-artifact@"));
    expect(upload.if).toBe("${{ always() }}");
    expect(upload.with["retention-days"]).toBe(7);
    // No secrets or write token reach this job: it never publishes (registry publishing is parked).
    expect(ciSource).not.toMatch(/\bsecrets\./);
    expect(ci.permissions).toEqual({ contents: "read" });

    // The script is syntactically valid bash (execFileSync throws on a non-zero exit).
    execFileSync("bash", ["-n", imageCheckPath]);
    // The fix-up validator and CLI parse too (the validator is Node-only, the CLI plain bash).
    execFileSync(process.execPath, ["--check", fixupValidatorPath]);
    execFileSync("bash", ["-n", fixupCliPath]);

    // Comments cannot satisfy a flag: match the code only, with line continuations joined.
    const code = imageCheckSource
      .split("\n")
      .filter((line) => !/^\s*#/.test(line))
      .join("\n")
      .replace(/\\\n/g, " ");
    expect(code).toContain("--platform linux/amd64,linux/arm64");
    expect(code).toContain("--install arm64");
    const trivyScan = code.split("\n").find((line) => line.includes("image --input"));
    expect(trivyScan).toBeTruthy();
    for (const flag of ["--scanners vuln", "--pkg-types os", "--ignore-unfixed", "--severity HIGH,CRITICAL", "--exit-code 1"]) {
      expect(trivyScan).toContain(flag);
    }
    // The blocking property: Trivy's exit status is captured, and the script exits with it after
    // the report guards; a clean exit with a missing report or without an os-pkgs target still fails.
    expect(code).toContain("|| scan_status=$?");
    expect(code).toContain('exit "$scan_status"');
    expect(code).toContain('"os-pkgs"');
    expect(code).toContain("no OS-package target");
    expect(code).toMatch(/elif \[ "\$scan_status" -eq 0 \]; then[\s\S]*?exit 1/);

    // Every image the script runs is pinned by tag AND digest.
    expect(imageCheckSource).toMatch(/moby\/buildkit:v[\d.]+@sha256:[0-9a-f]{64}/);
    expect(imageCheckSource).toMatch(/tonistiigi\/binfmt:qemu-v[\d.]+-\d+@sha256:[0-9a-f]{64}/);
    const trivyPin = /ghcr\.io\/aquasecurity\/trivy:[\d.]+@sha256:[0-9a-f]{64}/;
    const scriptTrivy = imageCheckSource.match(trivyPin)?.[0];
    const advisoryScan = ci.jobs["gradle-vulnerability-scan"].steps.map((step) => step.run ?? "").join("\n");
    expect(scriptTrivy).toBeTruthy();
    expect(advisoryScan.match(trivyPin)?.[0]).toBe(scriptTrivy); // one Trivy version for both scans

    // Nothing is published.
    expect(code).not.toMatch(/push|type=registry|type=image|docker login/);
    expect(code).toMatch(/--output "type=docker,dest=/); // the only output: a local tar
  });

  it("fails the API lint on warnings for both the contract and the conformant fixture", () => {
    const lintApi = JSON.parse(readFileSync(resolve(repoRoot, "web/package.json"), "utf8")).scripts["lint:api"];
    expect(lintApi).toContain("--fail-severity=warn");
    const invocations = lintApi.split("&&").map((part) => part.trim());
    expect(invocations).toHaveLength(2); // the contract and the fixture
    for (const invocation of invocations) expect(invocation).toContain("--fail-severity=warn");
  });

  it("supplies the pre-change GraphQL schema baseline with full Git history", () => {
    const backend = parse(ciSource).jobs.backend;
    const checkout = backend.steps.find((step) => step.uses?.startsWith("actions/checkout@"));
    expect(checkout.with["fetch-depth"]).toBe(0);
    const baseline = backend.env.GRAPHQL_BASELINE_REVISION;
    for (const eventBase of ["pull_request.base.sha", "merge_group.base_sha", "event.before"]) {
      expect(baseline).toContain(eventBase);
    }
    expect(baseline).not.toContain("github.sha");
    // A force-pushed branch's unreachable before SHA falls back to its merge-base, for push events only.
    const resolver = backend.steps.find((step) => step.id === "baseline");
    expect(resolver.run).toContain('"$GITHUB_EVENT_NAME" = "push"');
    expect(resolver.run).toContain("git cat-file -e");
    expect(resolver.run).toContain("git merge-base origin/master HEAD");
    const build = backend.steps.find((step) => step.run?.startsWith("./gradlew build"));
    expect(build.env.GRAPHQL_BASELINE_REVISION).toBe("${{ steps.baseline.outputs.revision }}");
    const smokeSteps = parse(e2eSource).jobs.e2e.steps;
    expect(smokeSteps.some((step) => step.run === "npm run smoke:graphql -- compose")).toBe(true);
  });

  it("cleans only the explicit disposable CI project even after setup failure", () => {
    const workflow = parse(e2eSource);
    expect(workflow.on).toHaveProperty("workflow_call");
    const steps = workflow.jobs.e2e.steps ?? [];
    // Every compose call carries the SSO overlay pair, so the stub identity provider is started, logged and removed too.
    const files = "-f docker-compose.yaml -f e2e/compose.sso.yaml";
    expect(steps.some((step) => step.run === `docker compose -p toadie-ci ${files} up -d --build`)).toBe(true);
    const cleanup = steps.find((step) => step.run?.includes("down --volumes"));
    expect(cleanup?.if).toBe("${{ always() }}");
    expect(cleanup?.run).toBe(`docker compose -p toadie-ci ${files} down --volumes --remove-orphans`);
    const logs = steps.find((step) => step.run?.includes("logs --no-color"));
    expect(logs?.run).toBe(`docker compose -p toadie-ci ${files} logs --no-color > e2e/stack.log`);
    const wait = steps.find((step) => step.run?.includes("/readyz"));
    expect(wait?.run).toContain("http://localhost:18090/healthz");
    expect(steps.some((step) => step.run?.includes("npm run typecheck && npm run check:scenarios"))).toBe(true);
    // No compose invocation of the project may omit the overlay.
    for (const step of steps) if (step.run?.includes("docker compose")) expect(step.run).toContain(files);
  });

  it("keeps the SSO e2e overlay to the stub identity provider on the Dockerfile's Node major, with no fixed container name", () => {
    const overlay = parse(ssoOverlaySource);
    // Digest-pinned with its own digest (Dependabot's docker-compose ecosystem bumps it), on the same Node major as the
    // Dockerfile's SPA build stage; only the major is compared, so a Dockerfile-only bump never turns this red.
    const dockerfileNode = dockerfileSource.match(/^FROM (?:--platform=\$BUILDPLATFORM )?node:(\d+)-alpine@sha256:[0-9a-f]{64} AS web$/m)?.[1];
    expect(dockerfileNode).toBeTruthy();
    expect(overlay.services["stub-idp"].image).toMatch(new RegExp(`^node:${dockerfileNode}-alpine@sha256:[0-9a-f]{64}$`));
    expect(Object.keys(overlay.services).sort()).toEqual(["app", "stub-idp"]);
    for (const service of Object.values(overlay.services)) expect(service).not.toHaveProperty("container_name");
    // Loopback only, like every demo service.
    for (const port of overlay.services["stub-idp"].ports) expect(port).toMatch(/^127\.0\.0\.1:/);
    // The stub's issuer is the app's SSO_ISSUER, and the app waits for the stub.
    expect(overlay.services["stub-idp"].environment.STUB_IDP_ISSUER).toBe(overlay.services.app.environment.SSO_ISSUER);
    expect(overlay.services.app.depends_on["stub-idp"].condition).toBe("service_healthy");
    // One variable feeds both ends of the sign-out round trip: the stub's registered post-logout redirect and the app's own (blank = derived).
    expect(overlay.services["stub-idp"].environment.STUB_IDP_POST_LOGOUT_REDIRECT_URIS).toContain("${SSO_POST_LOGOUT_REDIRECT_URI:-");
    expect(overlay.services.app.environment.SSO_POST_LOGOUT_REDIRECT_URI).toBe("${SSO_POST_LOGOUT_REDIRECT_URI:-}");
    // The healthcheck names the IPv4 loopback: alpine's `localhost` is ::1 first and busybox wget never falls back.
    expect(overlay.services["stub-idp"].healthcheck.test.join(" ")).toContain("http://127.0.0.1:");
    // The overlay relies on the base file running the app in development mode (the only mode accepting an http issuer).
    expect(parse(composeSource).services.app.environment.KTOR_DEVELOPMENT).toBe("true");
  });

  it("runs the container as a non-root user", () => {
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    const userLine = runtimeStage.match(/^USER\s+(\S+)$/m)?.[1];
    expect(userLine).toBeTruthy();
    expect(userLine).not.toBe("root");
  });

  it("bakes MALLOC_ARENA_MAX=2 into the runtime stage so compose and k8s both inherit it", () => {
    // Native-memory bound (.claude/docs/security.md "Entity read memory budget" - Heap layout): without it
    // glibc keeps 8 x cores malloc arenas, ~2 MiB resident per JVM thread.
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    expect(runtimeStage).toMatch(/^ENV MALLOC_ARENA_MAX=2$/m);
    // Neither deployment descriptor may override it with a looser value.
    expect(composeSource).not.toContain("MALLOC_ARENA_MAX");
    expect(appDeploymentSource).not.toContain("MALLOC_ARENA_MAX");
  });

  it("gives the app the same memory limit in compose and k8s", () => {
    // security.md "Entity read memory budget" - Heap layout holds the measured peaks behind the number.
    const [app] = parse(appDeploymentSource).spec.template.spec.containers;
    expect(parse(composeSource).services.app.mem_limit).toBe("640m");
    expect(app.resources.limits.memory).toBe("640Mi");
  });

  it("passes the optional telemetry build identity through compose into the runtime stage, declared after every COPY and RUN", () => {
    // observability.md "Telemetry": the sampler records TOADIE_BUILD_VERSION/TOADIE_BUILD_COMMIT on its process row; empty = null.
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    const lines = runtimeStage.split("\n");
    const lastBuildStep = Math.max(...lines.map((line, i) => (/^(COPY|RUN)\s/.test(line) ? i : -1)));
    for (const name of ["TOADIE_BUILD_VERSION", "TOADIE_BUILD_COMMIT"]) {
      const arg = lines.findIndex((line) => line === `ARG ${name}=""`);
      expect(arg, `${name} ARG in the runtime stage`).toBeGreaterThan(lastBuildStep);
      expect(runtimeStage).toContain(`${name}=$${name}`);
      // Compose forwards the host variable, empty when unset, so `docker compose up --build` leaves the columns null.
      expect(parse(composeSource).services.app.build.args[name]).toBe("${" + name + ":-}");
    }
  });

  it("pins the Temurin build stage to the local toolchain's exact patch and the runtime to the same update", () => {
    const localVersion = toolchainSource.match(/^java = "temurin-([^"]+)"$/m)?.[1];
    expect(localVersion).toBeTruthy();
    const dockerTag = dockerTagOf(localVersion);
    const tags = (kind) => [...dockerfileSource.matchAll(new RegExp(`eclipse-temurin:(\\S+?)-${kind}(?:@sha256:[0-9a-f]{64})?\\b`, "g"))].map((m) => m[1]);
    // The build JDK must match mise/CI exactly; the runtime JRE may run a respin ahead (below).
    expect(tags("jdk")).toEqual([dockerTag]);
    expect(tags("jre")).toHaveLength(1);
    expect(runtimeFollowsToolchain(tags("jre")[0], dockerTag)).toBe(true);
  });

  it("lets the runtime JRE run a respin of the toolchain's update, never a different update", () => {
    expect(runtimeFollowsToolchain("21.0.12_8", "21.0.12_8")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.12.1_1", "21.0.12_8")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.12.2_3", "21.0.12_8")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.13_9", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.13.1_1", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.120_8", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("17.0.12_8", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.12.1", "21.0.12_8")).toBe(false);
    expect(runtimeFollowsToolchain("21.0.12.1_1", "21.0.12.1_1")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.12.2_1", "21.0.12.1_1")).toBe(true);
    expect(runtimeFollowsToolchain("21.0.13_9", "21.0.12.1_1")).toBe(false);
  });

  it("maps mise release names and Adoptium semver, respins included, to the Docker Hub tag", () => {
    expect(dockerTagOf("21.0.11+10.0.LTS")).toBe("21.0.11_10");
    expect(dockerTagOf("21.0.12+8.0.LTS")).toBe("21.0.12_8");
    expect(dockerTagOf("21.0.12+101.0.LTS")).toBe("21.0.12.1_1");
    expect(dockerTagOf("21.0.12+203.0.LTS")).toBe("21.0.12.2_3");
    expect(dockerTagOf("21.0.13.1+2.0.LTS")).toBe("21.0.13.1_2");
    expect(dockerTagOf("21.0.13+100000002.0.LTS")).toBe("21.0.13.1_2");
    expect(() => dockerTagOf("21.0.12+8")).toThrow();
  });

  it("reads mise's release name and Adoptium's semver of one respin as the same build", () => {
    expect(temurinBuildOf("21.0.13.1+2.0.LTS")).toEqual(temurinBuildOf("21.0.13+100000002.0.LTS"));
    expect(temurinBuildOf("21.0.12.1+1.0.LTS")).toEqual(temurinBuildOf("21.0.12+101.0.LTS"));
    expect(temurinBuildOf("21.0.13+9.0.LTS")).not.toEqual(temurinBuildOf("21.0.13.1+2.0.LTS"));
    expect(temurinBuildOf("21.0.13+9.0.LTS")).toEqual({ update: "21.0.13", respin: 0, build: 9 });
  });

  it("pins every Dockerfile base image by sha256 digest", () => {
    const froms = dockerfileSource.split("\n").filter((line) => /^FROM\s/.test(line));
    expect(froms).toHaveLength(3);
    for (const line of froms) expect(line).toMatch(/^FROM\s+(--platform=\$BUILDPLATFORM\s+)?\S+@sha256:[0-9a-f]{64}(\s+AS\s+\S+)?$/);
  });

  it("retries a failed download in the image build and the backend job, with the checksums still enforced", () => {
    const wrapper = readFileSync(resolve(repoRoot, "gradle/wrapper/gradle-wrapper.properties"), "utf8");
    expect(wrapper).toMatch(/^retries=3$/m);
    expect(wrapper).toMatch(/^networkTimeout=30000$/m);
    expect(wrapper).toMatch(/^distributionSha256Sum=[0-9a-f]{64}$/m);
    const steps = dockerfileSource
      .replaceAll("\\\n", " ")
      .split("\n")
      .filter((line) => /^RUN\b.*\.\/gradlew\b/.test(line));
    expect(steps).toHaveLength(2);
    const backend = parse(ciSource).jobs.backend.steps;
    const download = backend.findIndex((step) => step.name === "Download the Gradle plugins");
    const build = backend.findIndex((step) => step.run?.startsWith("./gradlew build"));
    expect(download).toBeGreaterThanOrEqual(0);
    expect(download).toBeLessThan(build);
    expect(backend[download].run).toContain("./gradlew help --dependency-verification strict");
    expect(backend[build].run).not.toMatch(/\bfor\b|\|\|/); // a failed test is never run again
    for (const script of [...steps.map((step) => step.replace(/^RUN /, "")), backend[download].run]) {
      expect(script).not.toMatch(/--dependency-verification (?!strict\b)|-F\s/);
      const run = (failures) => {
        const dir = mkdtempSync(join(tmpdir(), "gradle-retry-"));
        try {
          writeFileSync(join(dir, "sleep"), "#!/bin/sh\n", { mode: 0o755 });
          writeFileSync(join(dir, "gradlew"), `#!/bin/sh\necho x >> calls\n[ "$(wc -l < calls)" -gt ${failures} ]\n`, { mode: 0o755 });
          const { status } = spawnSync("/bin/sh", ["-c", script], { cwd: dir, env: { PATH: `${dir}${delimiter}/usr/bin${delimiter}/bin` } });
          return { status, calls: readFileSync(join(dir, "calls"), "utf8").trim().split("\n").length };
        } finally {
          rmSync(dir, { recursive: true, force: true });
        }
      };
      expect(run(0)).toEqual({ status: 0, calls: 1 });
      expect(run(3)).toEqual({ status: 0, calls: 4 });
      expect(run(4)).toEqual({ status: 1, calls: 4 });
    }
  });

  it("pins every remote GitHub Action by full commit SHA with its release tag as a comment", () => {
    // A tag can be moved; a commit cannot. Dependabot's github-actions ecosystem bumps the SHA and the comment together.
    for (const source of [ciSource, e2eSource, fixupWorkflowSource]) {
      const uses = source.split("\n").filter((line) => /^\s*(- )?uses:\s/.test(line));
      expect(uses.length).toBeGreaterThan(0);
      for (const line of uses) {
        if (/uses:\s+\.\//.test(line)) continue;
        expect(line).toMatch(/uses:\s+[\w.-]+\/[\w.-]+(\/[\w.-]+)*@[0-9a-f]{40} # v\d+\.\d+\.\d+$/); // a sub-action (upload-artifact/merge) included
      }
    }
  });

  it("keeps every node_modules tree and the e2e outputs out of the Docker build context", () => {
    const ignored = readFileSync(resolve(repoRoot, ".dockerignore"), "utf8").split("\n");
    for (const entry of ["**/node_modules/", "e2e/test-results/", "e2e/playwright-report/"]) expect(ignored).toContain(entry);
  });

  it("groups only manual e2e dispatches per ref, never sharing a group with the calling CI run", () => {
    const { concurrency } = parse(e2eSource);
    expect(concurrency["cancel-in-progress"]).toBe(false);
    expect(concurrency.group).toBe(
      "${{ github.workflow == 'e2e' && format('e2e-dispatch-{0}', github.ref) || format('e2e-call-{0}', github.run_id) }}",
    );
    expect(parse(e2eSource).name).toBe("e2e");
  });

  it("pins every compose and k8s image by tag and multi-arch digest, with one PostgreSQL tag across both", () => {
    const pinned = /^[\w./-]+:[\w.-]+@sha256:[0-9a-f]{64}$/;
    const composeImages = Object.values(parse(composeSource).services).flatMap((service) => service.image ?? []);
    expect(composeImages).toHaveLength(2);
    for (const image of composeImages) expect(image).toMatch(pinned);
    const k8sImage = parse(postgresDeploymentSource).spec.template.spec.containers[0].image;
    expect(k8sImage).toMatch(pinned);
    const tagOf = (image) => image.split("@")[0];
    expect(tagOf(k8sImage)).toBe(tagOf(parse(composeSource).services.postgres.image));
  });

  it("cross-builds: the two build stages run on the build platform, only the runtime stage is per-platform", () => {
    // web/dist and the installDist JARs are platform-independent, so a multi-arch build compiles them
    // once; the runtime stage (and its emulated useradd) is the only stage that follows the target.
    const froms = dockerfileSource.split("\n").filter((line) => /^FROM\s/.test(line));
    const stage = (name) => froms.find((line) => line.endsWith(` AS ${name}`));
    expect(stage("web")).toMatch(/^FROM --platform=\$BUILDPLATFORM node:/);
    expect(stage("server")).toMatch(/^FROM --platform=\$BUILDPLATFORM eclipse-temurin:/);
    expect(stage("runtime")).not.toContain("--platform");
  });

  it("keeps the Node major identical across mise.toml, the Dockerfile and both workflows", () => {
    const miseMajor = toolchainSource.match(/^node = "(\d+)/m)?.[1];
    expect(miseMajor).toBeTruthy();
    expect(dockerfileSource.match(/^FROM (?:--platform=\$BUILDPLATFORM )?node:(\d+)-alpine/m)?.[1]).toBe(miseMajor);
    const setupNodeVersions = (source) =>
      Object.values(parse(source).jobs)
        .flatMap((job) => job.steps ?? [])
        .filter((step) => step.uses?.startsWith("actions/setup-node@"))
        .map((step) => String(step.with["node-version"]));
    for (const source of [ciSource, e2eSource]) {
      const versions = setupNodeVersions(source);
      expect(versions.length).toBeGreaterThan(0);
      for (const version of versions) expect(version).toBe(miseMajor);
    }
  });

  it("gives the image its own HEALTHCHECK probing /readyz", () => {
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    const healthcheck = runtimeStage.match(/^HEALTHCHECK\s.*$/m)?.[0];
    expect(healthcheck).toBeTruthy();
    expect(healthcheck).toContain("CMD");
    expect(healthcheck).toContain("/readyz");
  });

  it("makes the image HEALTHCHECK a real check in production mode: the forwarded-proto header and an exact 200", () => {
    // The image runs KTOR_DEVELOPMENT=false, where HttpsRedirect answers a plain-HTTP /readyz with a 301.
    // `curl --fail` passes on a 3xx, so a bare probe stays green whatever the database does. The app honours
    // X-Forwarded-Proto only behind HTTP_BEHIND_PROXY=true (plugins/Http.kt), which the k8s Deployment sets too.
    const runtimeStage = dockerfileSource.slice(dockerfileSource.indexOf("AS runtime"));
    expect(runtimeStage).toMatch(/^ENV KTOR_DEVELOPMENT=false$/m);
    const healthcheck = runtimeStage.match(/^HEALTHCHECK\s.*$/m)[0];
    expect(healthcheck).toMatch(/X-Forwarded-Proto: https/);
    expect(healthcheck).toContain("%{http_code}");
    expect(healthcheck).toMatch(/= 200\b/);
    expect(healthcheck).not.toContain("--fail");
    const readiness = parse(appDeploymentSource).spec.template.spec.containers[0].readinessProbe.httpGet;
    expect(readiness.httpHeaders).toContainEqual({ name: "X-Forwarded-Proto", value: "https" });
  });

  it("passes the OpenTelemetry exporter selectors through compose and the k8s Deployment with the code's defaults, and no endpoint", () => {
    // The defaults are parsed from the code, never restated here.
    const defaults = Object.fromEntries(
      [...openTelemetrySource.matchAll(/"otel\.(\w+)\.exporter"\s+to\s+"([^"]+)"/g)].map(([, signal, value]) => [signal, value]),
    );
    expect(Object.keys(defaults).sort()).toEqual(["logs", "metrics", "traces"]);

    const environment = parse(composeSource).services.app.environment;
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    for (const [signal, value] of Object.entries(defaults)) {
      const name = `OTEL_${signal.toUpperCase()}_EXPORTER`;
      expect(environment[name]).toBe(`\${${name}:-${value}}`);
      expect(env.find((entry) => entry.name === name)?.value).toBe(value);
    }

    // A default endpoint is not neutral for gRPC, so the operator adds it.
    expect(environment).not.toHaveProperty("OTEL_EXPORTER_OTLP_ENDPOINT");
    expect(env.find((entry) => entry.name === "OTEL_EXPORTER_OTLP_ENDPOINT")).toBeUndefined();
  });

  it("keeps SSO opt-in: every k8s SSO key is optional, the client secret comes from the Secret, and the base compose stack has none", () => {
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    const sso = env.filter((entry) => entry.name.startsWith("SSO_"));
    expect(sso.map((entry) => entry.name).sort()).toEqual([
      "SSO_ALLOWED_EMAIL_DOMAINS",
      "SSO_CLIENT_ID",
      "SSO_CLIENT_SECRET",
      "SSO_ENABLED",
      "SSO_ISSUER",
      "SSO_LABEL",
      "SSO_POST_LOGOUT_REDIRECT_URI",
      "SSO_REDIRECT_URI",
      "SSO_SCOPES",
    ]);
    for (const entry of sso) {
      const ref = entry.valueFrom.secretKeyRef ?? entry.valueFrom.configMapKeyRef;
      expect(ref.optional, entry.name).toBe(true);
      expect(ref.key).toBe(entry.name);
      expect(ref.name).toBe(entry.name === "SSO_CLIENT_SECRET" ? "toadie-secrets" : "toadie-config");
    }
    expect(sso.find((entry) => entry.name === "SSO_CLIENT_SECRET").valueFrom).toHaveProperty("secretKeyRef");
    // SSO exists in compose only through the e2e overlay.
    expect(composeSource).not.toContain("SSO_");
  });

  it("keeps source host tokens opt-in: empty compose pass-throughs, optional Secret refs in k8s, blank defaults in application.yaml", () => {
    const names = ["SOURCE_GITHUB_TOKEN", "SOURCE_GITLAB_TOKENS"];
    const environment = parse(composeSource).services.app.environment;
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    const entries = env.filter((entry) => entry.name.startsWith("SOURCE_") && entry.name !== "SOURCE_CHECKS_ENABLED");
    expect(entries.map((entry) => entry.name).sort()).toEqual(names);
    // The YAML keys the server reads (SourceHostsConfig) sit under `sourceHosts`, one per variable.
    const block = applicationYamlSource.match(/^sourceHosts:\n((?: {2}.*\n?)+)/m)[1];
    expect(block).toMatch(/^ {2}github:\n(?: {4}#.*\n)* {4}token: "\$SOURCE_GITHUB_TOKEN:"$/m);
    expect(block).toMatch(/^ {2}gitlab:\n(?: {4}#.*\n)* {4}tokens: "\$SOURCE_GITLAB_TOKENS:"$/m);
    for (const name of names) {
      // Empty by default: with no token Toadie behaves exactly as before. Never a value in a committed file.
      expect(environment[name]).toBe(`\${${name}:-}`);
      expect(applicationYamlSource).toContain(`"$${name}:"`);
      // A token is a credential: the Secret, never the ConfigMap, and optional so an absent key changes nothing.
      const ref = entries.find((entry) => entry.name === name).valueFrom.secretKeyRef;
      expect(ref).toEqual({ name: "toadie-secrets", key: name, optional: true });
    }
  });

  it("wires the provider-checks switch: empty compose pass-through, optional ConfigMap ref in k8s, true by default in application.yaml", () => {
    expect(parse(composeSource).services.app.environment.SOURCE_CHECKS_ENABLED).toBe("${SOURCE_CHECKS_ENABLED:-}");
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    const entry = env.filter((candidate) => candidate.name === "SOURCE_CHECKS_ENABLED");
    expect(entry).toHaveLength(1);
    // A setting, not a credential: the ConfigMap like its neighbours, optional so an absent key keeps the checks on.
    expect(entry[0].valueFrom.configMapKeyRef).toEqual({ name: "toadie-config", key: "SOURCE_CHECKS_ENABLED", optional: true });
    expect(applicationYamlSource).toMatch(/^sourceHosts:\n {2}checksEnabled: "\$SOURCE_CHECKS_ENABLED:true"$/m);
  });

  it("keeps ADR conformance opt-in: every k8s key is an optional ConfigMap ref, compose defaults it off, and the e2e stack turns it on", () => {
    const env = parse(appDeploymentSource).spec.template.spec.containers[0].env;
    const conformance = env.filter((entry) => entry.name.startsWith("CONFORMANCE_"));
    expect(conformance.map((entry) => entry.name).sort()).toEqual([
      "CONFORMANCE_ATTESTATIONS_PER_MINUTE",
      "CONFORMANCE_ENABLED",
      "CONFORMANCE_MAX_RULES",
      "CONFORMANCE_MAX_SCOPE",
      "CONFORMANCE_RECONCILE_INTERVAL_SECONDS",
      "CONFORMANCE_REPOSITORY_PROPERTY",
      "CONFORMANCE_RESULTS_KEPT",
      "CONFORMANCE_RESULT_ROWS_PER_DAY",
      "CONFORMANCE_RESULT_ROWS_PER_MINUTE",
    ]);
    for (const entry of conformance) {
      const ref = entry.valueFrom.configMapKeyRef;
      expect(ref.optional, entry.name).toBe(true);
      expect(ref.key).toBe(entry.name);
      expect(ref.name).toBe("toadie-config");
    }
    expect(parse(composeSource).services.app.environment.CONFORMANCE_ENABLED).toBe("${CONFORMANCE_ENABLED:-false}");
    const start = parse(e2eSource).jobs.e2e.steps.find((step) => step.name === "Start isolated stack");
    expect(start.env.CONFORMANCE_ENABLED).toBe("true");
  });

  it("gives the compose app service a container healthcheck", () => {
    const compose = parse(composeSource);
    expect(compose.services.app.healthcheck).toBeTruthy();
    expect(compose.services.app.healthcheck.test).toBeTruthy();
  });

  it("keeps Dependabot covering every dependency-bearing directory", () => {
    const dependabot = parse(dependabotSource);
    const pairs = dependabot.updates.flatMap((update) =>
      (update.directories ?? [update.directory]).map((directory) => [directory, update["package-ecosystem"]]),
    );
    expect(pairs).toEqual(
      expect.arrayContaining([
        ["/web", "npm"],
        ["/e2e", "npm"],
        ["/", "gradle"],
        ["/", "github-actions"],
        ["/", "docker"],
        ["/k8s", "docker"],
        ["/", "docker-compose"],
        ["/e2e", "docker-compose"],
      ]),
    );
    expect(pairs).toHaveLength(8);
    // A PostgreSQL major is a data-directory upgrade, never a dependency PR, wherever the image is tracked.
    for (const ecosystem of ["docker", "docker-compose"]) {
      const update = dependabot.updates.find((entry) => entry["package-ecosystem"] === ecosystem);
      expect(update.ignore).toContainEqual({ "dependency-name": "postgres", "update-types": ["version-update:semver-major"] });
    }
  });

  it("the app Deployment recreates rather than rolls (single-instance posture)", () => {
    const app = parse(appDeploymentSource);
    expect(app.spec.replicas).toBe(1);
    expect(app.spec.strategy.type).toBe("Recreate");
    const postgres = parse(postgresDeploymentSource);
    expect(postgres.spec.replicas).toBe(1);
    expect(postgres.spec.strategy.type).toBe("Recreate");
  });

  it("keeps the k8s startupProbe budget above Ktor's startup timeout, which must cover Flyway's cold-start wait", () => {
    // The relationship is explained in .claude/docs/persistence.md "Cold start: Flyway waits for PostgreSQL".
    const probe = parse(appDeploymentSource).spec.template.spec.containers[0].startupProbe;
    const probeBudgetMillis = probe.periodSeconds * probe.failureThreshold * 1000;
    const startupTimeoutMillis = Number(parse(applicationYamlSource).ktor.application.startupTimeoutMillis);
    expect(Number.isInteger(startupTimeoutMillis)).toBe(true);
    // Ktor's 10 s default fails a boot whose Flyway is still waiting for PostgreSQL.
    expect(startupTimeoutMillis).toBeGreaterThan(10_000);
    expect(probeBudgetMillis).toBeGreaterThan(startupTimeoutMillis);
  });

  it("keeps the pod's termination grace above Ktor's shutdown timeout", () => {
    // The trade-off is in .claude/docs/persistence.md "Shutdown: in-flight requests on SIGTERM".
    const deployment = parse(applicationYamlSource).ktor.deployment ?? {};
    const shutdownTimeoutMillis = Number(deployment.shutdownTimeout ?? 5_000);
    const graceSeconds = parse(appDeploymentSource).spec.template.spec.terminationGracePeriodSeconds ?? 30;
    expect(graceSeconds * 1000).toBeGreaterThan(shutdownTimeoutMillis);
  });

  it("the app pod and container declare full security context (non-root, read-only root, no capabilities)", () => {
    const app = parse(appDeploymentSource);
    const podSecurityContext = app.spec.template.spec.securityContext;
    expect(podSecurityContext.runAsNonRoot).toBe(true);
    expect(podSecurityContext.runAsUser).toBe(10001);
    expect(podSecurityContext.runAsGroup).toBe(10001);
    expect(podSecurityContext.seccompProfile.type).toBe("RuntimeDefault");

    const appContainer = app.spec.template.spec.containers[0];
    const containerSecurityContext = appContainer.securityContext;
    expect(containerSecurityContext.allowPrivilegeEscalation).toBe(false);
    expect(containerSecurityContext.readOnlyRootFilesystem).toBe(true);
    expect(containerSecurityContext.capabilities.drop).toEqual(["ALL"]);

    const tmpVolume = app.spec.template.spec.volumes.find((v) => v.name === "tmp");
    expect(tmpVolume).toBeDefined();
    expect(tmpVolume.emptyDir).toBeDefined();

    const tmpVolumeMount = appContainer.volumeMounts.find((v) => v.name === "tmp");
    expect(tmpVolumeMount).toBeDefined();
    expect(tmpVolumeMount.mountPath).toBe("/tmp");
  });

  it("runs the bundled PostgreSQL as uid 70 with the PVC group-writable, a read-only root and bounded resources", () => {
    const pod = parse(postgresDeploymentSource).spec.template.spec;
    expect(pod.securityContext).toMatchObject({
      runAsNonRoot: true,
      runAsUser: 70,
      runAsGroup: 70,
      fsGroup: 70,
      seccompProfile: { type: "RuntimeDefault" },
    });
    const container = pod.containers[0];
    expect(container.securityContext.allowPrivilegeEscalation).toBe(false);
    expect(container.securityContext.readOnlyRootFilesystem).toBe(true);
    expect(container.securityContext.capabilities.drop).toEqual(["ALL"]);
    expect(container.resources.requests.memory).toBeDefined();
    expect(container.resources.requests.cpu).toBeDefined();
    expect(container.resources.limits.memory).toBeDefined();
    // Under a read-only root postgres needs its socket directory and /tmp writable; the data lives on the PVC.
    const mounts = Object.fromEntries(container.volumeMounts.map((mount) => [mount.mountPath, mount.name]));
    expect(mounts["/var/lib/postgresql"]).toBe("postgres-data");
    for (const path of ["/var/run/postgresql", "/tmp"]) {
      const volume = pod.volumes.find((candidate) => candidate.name === mounts[path]);
      expect(volume?.emptyDir, path).toBeDefined();
    }
  });
});

describe("Dependabot Gradle fix-up", () => {
  const workflow = parse(fixupWorkflowSource);
  const job = workflow.jobs.regenerate;
  const stepOf = (text) => job.steps.find((step) => (step.run ?? "").includes(text));
  const gradleHome = (step) => step.run.match(/GRADLE_USER_HOME="\$RUNNER_TEMP\/([^"]+)"/)?.[1];
  const buildTasks = parse(ciSource)
    .jobs.backend.steps.map((step) => step.run ?? "")
    .join("\n")
    .match(/\.\/gradlew (build :server:koverXmlReport :server:installDist)/)?.[1];

  it("runs unprivileged: two triggers, read-only token, no secrets, no write commands, no caches", () => {
    expect(Object.keys(workflow.on)).toEqual(["pull_request", "workflow_dispatch"]);
    expect(workflow.permissions).toEqual({ contents: "read" });
    expect(Object.values(workflow.jobs).filter((candidate) => candidate.permissions !== undefined)).toEqual([]);
    // Job-level and keyed on the PR number: a run the job guard skips (a fork's lookalike branch, a
    // maintainer's reopen) must not cancel the real one, and a branch name is attacker-chosen.
    expect(workflow.concurrency).toBeUndefined();
    expect(job.concurrency["cancel-in-progress"]).toBe(true);
    expect(job.concurrency.group).toContain("github.event.pull_request.number");
    expect(job.concurrency.group).not.toContain("head_ref");
    for (const step of job.steps) expect(step.run ?? "", "an expression inside run: would be script injection").not.toContain("${{");
    for (const forbidden of [
      /\bsecrets\b/,
      /contents:\s*write/,
      /actions:\s*write/,
      /pull-requests:\s*write/,
      /github\.token|GITHUB_TOKEN/,
      /git push|gh pr |gh workflow run|gh api/,
      /actions\/cache|gradle\/actions|download-artifact/,
      /pull_request_target|workflow_run/,
    ]) {
      expect(fixupWorkflowSource).not.toMatch(forbidden);
    }
    expect(job["timeout-minutes"]).toBeLessThanOrEqual(60);
  });

  it("only runs for Dependabot's own Gradle branches (or a manual dispatch)", () => {
    expect(job.if).toContain("github.event_name == 'workflow_dispatch'");
    expect(job.if).toContain("github.actor == 'dependabot[bot]'");
    expect(job.if).toContain("github.event.pull_request.head.repo.full_name == github.repository");
    expect(job.if).toContain("startsWith(github.head_ref, 'dependabot/gradle/')");
  });

  it("checks out the PR head, not the merge ref, with full history and no stored credentials", () => {
    const checkout = job.steps.find((step) => step.uses?.startsWith("actions/checkout@"));
    expect(checkout.with.ref).toContain("github.event.pull_request.head.sha");
    expect(checkout.with.ref).toContain("github.sha"); // a dispatch is pinned to its SHA too, never a movable ref
    expect(checkout.with.ref).not.toContain("github.ref");
    expect(checkout.with["persist-credentials"]).toBe(false);
    expect(checkout.with["fetch-depth"]).toBe(0);
    const javaSetup = job.steps.find((step) => step.uses?.startsWith("actions/setup-java@"));
    expect(javaSetup.with.distribution).toBe("temurin");
    expect(temurinBuildOf(javaSetup.with["java-version"])).toEqual(temurinBuildOf(toolchainSource.match(/^java = "temurin-([^"]+)"$/m)?.[1])); // same build, Adoptium semver
    expect(javaSetup.with).not.toHaveProperty("cache");
  });

  it("generates from one empty Gradle home and proves from another, strictly and without write flags", () => {
    expect(buildTasks).toBeTruthy();
    const generate = stepOf("--write-locks");
    const prove = stepOf("--dependency-verification strict");
    expect(generate.run).toContain("--write-locks --write-verification-metadata sha256");
    expect(generate.run).toContain(`${buildTasks} --no-daemon`);
    expect(prove.run).not.toContain("--write-");
    expect(prove.run).toContain(`${buildTasks} --no-daemon`);
    expect(gradleHome(generate)).toBeTruthy();
    expect(gradleHome(prove)).toBeTruthy();
    expect(gradleHome(generate)).not.toBe(gradleHome(prove));
    // Generate, snapshot, prove, tripwire - in that order.
    const order = ["--write-locks", "tar -cf", "--dependency-verification strict", "cmp "].map((text) => job.steps.indexOf(stepOf(text)));
    expect(order).toEqual([...order].sort((a, b) => a - b));
    expect(new Set(order).size).toBe(4);
    expect(job.env.GRAPHQL_BASELINE_REVISION).toContain("github.event.pull_request.base.sha");
  });

  it("snapshots exactly the lockfiles and the verification metadata", () => {
    const files = tokens(job.env.FIXUP_FILES);
    files.delete("");
    expect([...files].sort()).toEqual([...lockfiles(repoRoot), "gradle/verification-metadata.xml"].sort());
  });

  it("uploads only the snapshot, for a week, named by the head SHA", () => {
    const upload = job.steps.find((step) => step.uses?.startsWith("actions/upload-artifact@"));
    expect(upload.with.name).toContain("env.HEAD_SHA");
    expect(upload.with["retention-days"]).toBeLessThanOrEqual(7);
    expect(upload.with["if-no-files-found"]).toBe("error");
    expect(upload.with.path).toMatch(/runner\.temp[^/]*\/fixup\/?$/);
    expect(job.env.HEAD_SHA).toContain("github.event.pull_request.head.sha");
  });

  it("stays out of the Quality gate and keeps Dependabot from rebasing over the fix-up", () => {
    expect(parse(ciSource).jobs["quality-gate"].needs).toEqual(["backend", "frontend", "gradle-vulnerability-scan", "image", "e2e"]);
    const gradle = parse(dependabotSource).updates.find((update) => update["package-ecosystem"] === "gradle");
    expect(gradle["rebase-strategy"]).toBe("disabled");
  });

  it("ships a maintainer CLI that parses and documents itself without touching the network", () => {
    execFileSync("bash", ["-n", fixupCliPath]);
    const help = execFileSync("bash", [fixupCliPath, "--help"], { encoding: "utf8" });
    expect(help).toContain("apply <pr>");
    expect(help).toContain("--accept-review");
    const cli = readFileSync(fixupCliPath, "utf8");
    expect(cli).toMatch(/set -euo pipefail/);
    const pushes = cli.split("\n").filter((line) => /\bpush\b/.test(line) && !/^\s*#/.test(line));
    expect(pushes.length).toBeGreaterThan(0);
    // A rejected push means a stale artifact, never a force: no -f/--force, no "+refspec" (also quoted), no deleting or mirroring.
    for (const line of pushes) expect(line).not.toMatch(/--force|--mirror|--delete|\s-f\b|[\s"']\+/);
    expect(cli).toContain("--print-allow-list"); // the file list is the validator's, not a third hard-coded copy
    expect(cli).toContain("core.hooksPath=/dev/null"); // no repository hook runs on the PR head's files
  });
});

describe("the conformance runner kit", () => {
  const kitDir = resolve(repoRoot, "tools/conformance-report");
  const reportPath = resolve(kitDir, "report.sh");
  const report = readFileSync(reportPath, "utf8");
  const action = parse(readFileSync(resolve(kitDir, "action.yml"), "utf8"));
  const step = action.runs.steps[0];
  const codeLines = (source) => source.split("\n").filter((line) => !/^\s*#/.test(line));

  // --- static pins, each with hostile samples proving the predicate is not bypassable ------------------------------------

  // Every `set` command in a source: the text after the word, for commands in command position.
  const setInvocations = (source) =>
    codeLines(source).flatMap((line) =>
      [...line.matchAll(/(?:^|[;&|({]\s*|\b(?:then|do|else|elif)\s+)\s*set(?:\s+([^;&|)\n]*))?/g)].map((match) => (match[1] ?? "").trim()),
    );
  const unsafeSets = (source, isAllowed) => setInvocations(source).filter((args) => !isAllowed(args));
  const reportSetAllowed = (args) => args === "+x" || args === "-eu";
  const actionSetAllowed = (args) => args === "-eu" || args === "--" || args.startsWith("-- ");

  // Every line naming the key is one of the known-safe lines, compared whole (a substring allow-rule let
  // `curl --oauth2-bearer "${TOADIE_CONFORMANCE_KEY:-}"` through).
  const KEY_LINES = [
    "TOADIE_CONFORMANCE_KEY  the `report` scope key (required; never echoed, never an argument)",
    '[ -n "${TOADIE_CONFORMANCE_KEY:-}" ] || die3 "TOADIE_CONFORMANCE_KEY is not set"',
    "case $TOADIE_CONFORMANCE_KEY in",
    String.raw`*[![:graph:]]* | *'"'* | *\\*) die3 "TOADIE_CONFORMANCE_KEY holds a character that is not allowed in a key" ;;`,
    String.raw`printf 'header = "Authorization: Bearer %s"\n' "$TOADIE_CONFORMANCE_KEY" |`,
    "unset TOADIE_CONFORMANCE_KEY",
  ];
  const keyLineViolations = (source) =>
    codeLines(source)
      .map((line) => line.trim())
      .filter((line) => line.includes("TOADIE_CONFORMANCE_KEY") && !KEY_LINES.includes(line));

  // -L / --location (also clustered, `-sL`) on any line of the script, continuation lines joined, comments included.
  const followsRedirects = (source) => /(^|\s)(-[A-Za-z]*L[A-Za-z]*|--location(-trusted)?)(\s|=|$)/m.test(source.replace(/\\\n\s*/g, " "));

  // Text outside double quotes: a `$INPUT_*` or a bare `$@` left in it is an unquoted expansion.
  const unquotedPart = (line) => line.replace(/"[^"]*"/g, '""');
  const unquotedExpansions = (source) =>
    codeLines(source).filter((line) => /\$\{?INPUT_|\$@|\$\{@\}/.test(unquotedPart(line)));

  it("is a POSIX sh script whose first commands are `set +x` and `set -eu` and that never traces", () => {
    expect(report.startsWith("#!/bin/sh\n")).toBe(true);
    const commands = codeLines(report).map((line) => line.trim()).filter(Boolean);
    expect(commands.slice(0, 2)).toEqual(["set +x", "set -eu"]);
    expect(unsafeSets(report, reportSetAllowed)).toEqual([]);
    expect(report).not.toMatch(/xtrace|\bsh\s+-\w*x\b|\bPS4\b/);
    expect(report).not.toMatch(/\[\[ |\bfunction\s+\w+|\bpipefail\b|<<<|\bsource\s/); // no bash-isms
    execFileSync("sh", ["-n", reportPath]);
    expect(execFileSync("sh", [reportPath, "--help"], { encoding: "utf8" })).toContain("Exit codes");
    // The predicate catches every way of switching tracing on.
    for (const hostile of ["set -x", "set -u -x", "set -eux", "set -o xtrace", "set ${DEBUG:+-x}", "if a; then set -x; fi", "a && set -x"]) {
      expect(unsafeSets(`${hostile}\n`, reportSetAllowed), hostile).not.toEqual([]);
    }
    expect(unsafeSets("set +x\nset -eu\n", reportSetAllowed)).toEqual([]);
  });

  it("keeps the key out of every process argument and every output", () => {
    expect(codeLines(report).some((line) => line.includes("TOADIE_CONFORMANCE_KEY"))).toBe(true);
    expect(keyLineViolations(report)).toEqual([]);
    // The line that prints the key feeds a pipe into curl's subshell, and curl reads its configuration from stdin.
    expect(report).toContain("curl -q --config -");
    expect(report).not.toMatch(/(-H|--header)[ =]+["']?Authorization/);
    expect(report).not.toMatch(/(curl|--header|-H)[^\n]*Bearer/);
    expect(report).not.toMatch(/--data(-\w+)?[ =]+["']?\$/); // the body is a file, never an argument value
    expect(report).toContain("--data-binary");
    for (const hostile of [
      'curl --oauth2-bearer "$TOADIE_CONFORMANCE_KEY" "$url"',
      'curl -u "x:${TOADIE_CONFORMANCE_KEY:-}" "$url"',
      'curl -H "Authorization: Bearer $TOADIE_CONFORMANCE_KEY" "$url"',
      'echo "$TOADIE_CONFORMANCE_KEY"',
      "printf '%s\\n' \"$TOADIE_CONFORMANCE_KEY\"",
      'k=$TOADIE_CONFORMANCE_KEY',
      '[ -n "${TOADIE_CONFORMANCE_KEY:-}" ] || echo "$TOADIE_CONFORMANCE_KEY"',
    ]) {
      expect(keyLineViolations(`${hostile}\n`), hostile).not.toEqual([]);
    }
  });

  it("allows plain http only for local stacks, never follows redirects and never lets a proxy see the key", () => {
    expect(report).toContain('--proto "$curl_proto"');
    expect(report).toContain("curl_proto='=https,http'"); // plain http stays possible for the local stacks only
    expect(report).toMatch(/https:\/\/\*\) curl_proto='=https' ;;/); // an https address pins curl to https
    expect(report).toContain("--noproxy localhost,127.0.0.1"); // plain http is local only, so no proxy ever sees a bearer
    expect(report).toContain("--max-filesize 1048576");
    expect(followsRedirects(report)).toBe(false);
    for (const hostile of ["curl -L url", "curl -sL url", "curl --location url", "curl --location-trusted url", "curl -s \\\n  -L url"]) {
      expect(followsRedirects(hostile), hostile).toBe(true);
    }
    expect(followsRedirects("curl -q --config - --silent --show-error --globoff")).toBe(false);
  });

  it("is a composite action whose single step is sh and takes every input through env", () => {
    expect(action.runs.using).toBe("composite");
    expect(action.runs.steps).toHaveLength(1);
    expect(step.shell).toBe("sh");
    expect(step.env.TOADIE_CONFORMANCE_KEY).toBe("${{ inputs.key }}");
    expect(action.inputs.key.required).toBe(true);
    for (const name of Object.keys(action.inputs).filter((input) => input !== "key")) {
      expect(step.env[`INPUT_${name.toUpperCase().replaceAll("-", "_")}`]).toBe(`\${{ inputs.${name} }}`);
    }
  });

  it("never interpolates an expression into the run script and expands every input quoted (script injection)", () => {
    expect(step.run).not.toContain("${{");
    expect(step.run).not.toMatch(/\binputs\./);
    expect(step.run).toContain('exec sh "$GITHUB_ACTION_PATH/report.sh" "$@"'); // no dependency on the exec bit
    expect(step.run).not.toMatch(/\$\{?TOADIE_CONFORMANCE_KEY/);
    expect(step.run).not.toMatch(/\beval\b|\b(?:ba|da)?sh\s+-c\b|`/);
    expect(unsafeSets(step.run, actionSetAllowed)).toEqual([]);
    expect(unquotedExpansions(step.run)).toEqual([]);
    for (const hostile of ["curl $INPUT_URL", "curl ${INPUT_URL}", "set -- $@", "x=$INPUT_MESSAGE", 'a "$INPUT_X" $INPUT_Y']) {
      expect(unquotedExpansions(`${hostile}\n`), hostile).not.toEqual([]);
    }
    expect(unquotedExpansions('exec sh "$GITHUB_ACTION_PATH/report.sh" "$@"\nset -- "$@" --message "${INPUT_MESSAGE}"\n')).toEqual([]);
    for (const hostile of ["set -x", "set -u -x", "set ${DEBUG:+-x}"]) expect(unsafeSets(`${hostile}\n`, actionSetAllowed), hostile).not.toEqual([]);
  });

  // --- behavioural tests: the real script, a fake Toadie on loopback and a curl stub ------------------------------------

  const KEY_MARK = "TKEYMARK-7f3a9c1e2b4d5a6f";
  const FAKE_KEY = `${KEY_MARK}-0123456789`;
  const RESULTS_PATH = "/integration/conformance/v1/results";
  const REPOSITORY = "https://github.com/acme/payments-api";
  // Always `sh` (bash in POSIX mode on macOS, dash on Debian); `dash` too where it is installed.
  const SHELLS = ["sh", "dash"].filter((shell) => spawnSync(shell, ["-c", "exit 0"]).status === 0);
  const BASE_ARGS = ["--rule", "ADR-0042", "--check", "chk-1", "--repository", REPOSITORY, "--verdict", "pass", "--run-id", "run-1", "--checked-at", "1700000000000"];

  const NO_RUN_ID_ARGS = BASE_ARGS.slice(0, 8); // rule, check, repository and verdict only
  const entityIdArgs = (id) => ["--rule", "ADR-0042", "--check", "chk-1", "--entity-id", id, "--verdict", "pass", "--run-id", "run-1", "--checked-at", "1700000000000"];

  let scratch;
  let stubBin;
  let fake;
  let answer = { status: 200, body: "" };

  const startFake = () => {
    const requests = [];
    const server = createServer((request, response) => {
      const chunks = [];
      request.on("data", (chunk) => chunks.push(chunk));
      request.on("end", () => {
        requests.push({ method: request.method, url: request.url, headers: request.headers, rawHeaders: request.rawHeaders, body: Buffer.concat(chunks).toString("utf8") });
        response.writeHead(answer.status, answer.headers ?? { "Content-Type": "application/json" });
        response.end(answer.body ?? "");
      });
    });
    return new Promise((done) => {
      server.listen(0, "127.0.0.1", () =>
        done({
          url: `http://127.0.0.1:${server.address().port}`,
          requests,
          close: () => new Promise((closed) => { server.closeAllConnections(); server.close(closed); }),
        }),
      );
    });
  };

  // curl stand-in: records its argv, environment, stdin and the request body file, then answers 200 ACCEPTED.
  const CURL_STUB = `#!/bin/sh
out=$STUB_OUT
: > "$out/argv"
env > "$out/env"
cat > "$out/stdin"
answer=
headers=
prev=
for a in "$@"; do
  printf '%s\\n' "$a" >> "$out/argv"
  case $prev in
    --output) answer=$a ;;
    --dump-header) headers=$a ;;
    --data-binary) cp "\${a#@}" "$out/body" ;;
  esac
  prev=$a
done
[ -z "$headers" ] || : > "$headers"
[ -z "$answer" ] || printf '%s' '{"results":[{"index":0,"status":"ACCEPTED","entity":null}]}' > "$answer"
printf '200'
`;

  beforeAll(async () => {
    scratch = mkdtempSync(join(tmpdir(), "toadie-kit-test-"));
    stubBin = join(scratch, "bin");
    mkdirSync(stubBin);
    writeFileSync(join(stubBin, "curl"), CURL_STUB, { mode: 0o755 });
    fake = await startFake();
  });

  afterAll(async () => {
    await fake.close();
    rmSync(scratch, { recursive: true, force: true });
  });

  const freshDir = () => mkdtempSync(join(scratch, "run-"));

  // Run `<shell> <script> <args>` under an EXPLICIT environment. The key never reaches the arguments, and neither
  // stream may ever hold it (every run of this suite is checked, refusals included).
  const runKit = ({ shell = "sh", script = reportPath, args = BASE_ARGS, env = {}, stubOut } = {}) =>
    new Promise((done, fail) => {
      const environment = { PATH: process.env.PATH, HOME: scratch, TMPDIR: scratch, TOADIE_CONFORMANCE_KEY: FAKE_KEY, ...env };
      if (stubOut) {
        environment.PATH = `${stubBin}${delimiter}${process.env.PATH}`;
        environment.STUB_OUT = stubOut;
      }
      for (const [name, value] of Object.entries(environment)) if (value === undefined) delete environment[name];
      const child = spawn(shell, [script, ...args], { env: environment, stdio: ["ignore", "pipe", "pipe"] });
      let stdout = "";
      let stderr = "";
      child.stdout.on("data", (chunk) => (stdout += chunk));
      child.stderr.on("data", (chunk) => (stderr += chunk));
      child.on("error", fail);
      child.on("close", (code) => {
        try {
          expect(`${stdout}${stderr}`, "the key must never be printed").not.toContain(KEY_MARK);
          done({ code, stdout, stderr });
        } catch (error) {
          fail(error);
        }
      });
    });

  const rowAnswer = (status, detail) => JSON.stringify({ results: [{ index: 0, status, entity: null, ...(detail ? { detail } : {}) }] });
  const problem = (status, detail) => JSON.stringify({ type: "urn:toadie:test", title: "Problem", status, detail });
  const PROBLEM_JSON = { "Content-Type": "application/problem+json" };
  const DETAIL = "One bound was broken.";

  const SCENARIOS = [
    ...["ACCEPTED", "DUPLICATE", "NOT_IN_SCOPE", "RULE_NOT_ACTIVE"].map((status) => ({
      name: `200 ${status}`,
      response: { status: 200, body: rowAnswer(status, status === "ACCEPTED" ? undefined : DETAIL) },
      code: 0,
      stdout: `ADR-0042 chk-1: ${status}`,
    })),
    ...["INVALID", "UNKNOWN_RULE", "UNKNOWN_ENTITY", "AMBIGUOUS_ENTITY", "MODE_MISMATCH"].map((status) => ({
      name: `200 ${status}`,
      response: { status: 200, body: rowAnswer(status, DETAIL) },
      code: 2,
      stdout: `ADR-0042 chk-1: ${status} (${DETAIL})`,
    })),
    ...[400, 401, 403, 404, 413].map((status) => ({
      name: `HTTP ${status}`,
      response: { status, headers: PROBLEM_JSON, body: problem(status, DETAIL) },
      code: 3,
      stderr: `Toadie answered HTTP ${status}`,
      detail: DETAIL,
    })),
    ...[408, 500, 503].map((status) => ({ name: `HTTP ${status}`, response: { status, headers: PROBLEM_JSON, body: problem(status, DETAIL) }, code: 4, stderr: `Toadie answered HTTP ${status}` })),
    { name: "HTTP 429 with Retry-After", response: { status: 429, headers: { ...PROBLEM_JSON, "Retry-After": "17" }, body: problem(429, DETAIL) }, code: 4, stderr: "Retry-After: 17 seconds" },
    { name: "an unreadable body", response: { status: 200, body: "<html>not json</html>" }, code: 4, stderr: "could not be read" },
    { name: "an empty body", response: { status: 200, body: "" }, code: 4, stderr: "could not be read", quiet: true },
    { name: "an unknown status in the answer", response: { status: 200, body: rowAnswer("SOMETHING_NEW") }, code: 4, stderr: "unknown status SOMETHING_NEW" },
    { name: "an unexpected HTTP status (a redirect is never followed)", response: { status: 302, headers: { Location: "/elsewhere" }, body: "" }, code: 4, stderr: "unexpected HTTP status 302", quiet: true },
  ];

  it("maps every Toadie answer to its documented exit code, with one bearer header and one request", async () => {
    for (const shell of SHELLS) {
      for (const scenario of SCENARIOS) {
        const label = `${scenario.name} under ${shell}`;
        fake.requests.length = 0;
        answer = scenario.response;
        const result = await runKit({ shell, env: { TOADIE_URL: fake.url } });
        expect(result.code, `${label}: ${result.stdout}${result.stderr}`).toBe(scenario.code);
        if (scenario.stdout) expect(result.stdout, label).toContain(scenario.stdout);
        if (scenario.stderr) expect(result.stderr, label).toContain(scenario.stderr);
        if (scenario.detail) expect(result.stderr, label).toContain(scenario.detail);
        if (scenario.quiet) expect(result.stderr, `${label}: no shell noise`).not.toMatch(/No such file|cannot open|Permission denied/i);
        expect(fake.requests, `${label}: exactly one request, no redirect followed`).toHaveLength(1);
        const [received] = fake.requests;
        expect(received.method, label).toBe("POST");
        expect(received.url, label).toBe(RESULTS_PATH);
        const bearers = received.rawHeaders.filter((name, index) => index % 2 === 0 && name.toLowerCase() === "authorization");
        expect(bearers, `${label}: one Authorization header`).toHaveLength(1);
        expect(received.headers.authorization, label).toBe(`Bearer ${FAKE_KEY}`);
        expect(received.headers["content-type"], label).toBe("application/json");
      }
    }
    // The script removes its scratch directory on every path.
    expect(readdirSync(scratch).filter((name) => name.startsWith("toadie-report."))).toEqual([]);
  }, 60_000);

  it("reports a transport failure (nothing listening) as exit 4", async () => {
    const result = await runKit({ env: { TOADIE_URL: "http://127.0.0.1:1" } });
    expect(result.code).toBe(4);
    expect(result.stderr).toContain("the request failed");
  }, 30_000);

  it("sends a JSON body with the expected fields, escaping quotes and backslashes", async () => {
    answer = { status: 200, headers: { "Content-Type": "application/json" }, body: rowAnswer("ACCEPTED") };
    const message = String.raw`say "hi" \ back \" and \\ done`;
    const check = String.raw`chk"\1`;
    fake.requests.length = 0;
    const result = await runKit({
      env: { TOADIE_URL: `${fake.url}//` },
      args: ["--rule", "ADR-0042", "--check", check, "--repository", REPOSITORY, "--verdict", "FAIL", "--run-id", "run-1",
        "--checked-at", "0", "--evidence", "https://ci.example.com/run/1?x=1", "--message", message],
    });
    expect(result.code, result.stderr).toBe(0);
    expect(fake.requests[0].url).toBe(RESULTS_PATH); // trailing slashes of the base URL are trimmed
    expect(JSON.parse(fake.requests[0].body)).toEqual({
      runId: "run-1",
      results: [{ rule: "ADR-0042", checkId: check, entity: { repository: REPOSITORY }, verdict: "FAIL", checkedAt: 0, evidenceUrl: "https://ci.example.com/run/1?x=1", message }],
    });

    // The identity form, the default checkedAt and the CI run-id defaults.
    fake.requests.length = 0;
    const before = Date.now();
    const byIdentity = await runKit({
      env: { TOADIE_URL: fake.url, GITHUB_RUN_ID: "123", GITHUB_RUN_ATTEMPT: "2" },
      args: ["--rule", "ADR-0042", "--check", "chk-1", "--blueprint", "service", "--identifier", "payments", "--verdict", "error"],
    });
    expect(byIdentity.code, byIdentity.stderr).toBe(0);
    const body = JSON.parse(fake.requests[0].body);
    expect(body.runId).toBe("123-2");
    expect(body.results[0].entity).toEqual({ blueprint: "service", identifier: "payments" });
    expect(body.results[0].verdict).toBe("ERROR");
    expect(body.results[0].checkedAt).toBeGreaterThanOrEqual(before - 1000);
    expect(body.results[0].checkedAt).toBeLessThanOrEqual(Date.now() + 1000);
    expect(body.results[0]).not.toHaveProperty("message");

    // A-CR-1: not-applicable (any case, hyphen or underscore) is the contract's NOT_APPLICABLE.
    for (const spelling of ["not-applicable", "NOT_APPLICABLE", "Not-Applicable", "not_applicable"]) {
      fake.requests.length = 0;
      const notApplicable = await runKit({
        env: { TOADIE_URL: fake.url },
        args: [...BASE_ARGS.slice(0, 6), "--verdict", spelling, "--run-id", "run-na", "--message", "The check does not apply: no web module"],
      });
      expect(notApplicable.code, `${spelling}: ${notApplicable.stderr}`).toBe(0);
      expect(JSON.parse(fake.requests[0].body).results[0].verdict, spelling).toBe("NOT_APPLICABLE");
    }

    fake.requests.length = 0;
    await runKit({ env: { TOADIE_URL: fake.url, CI_PIPELINE_ID: "77", CI_JOB_ID: "9" }, args: NO_RUN_ID_ARGS });
    expect(JSON.parse(fake.requests[0].body).runId).toBe("77-9");
  }, 30_000);

  it("names the entity by its id with --entity-id: a JSON number, never a string", async () => {
    answer = { status: 200, headers: { "Content-Type": "application/json" }, body: rowAnswer("ACCEPTED") };
    for (const id of ["1", "42", "2147483647"]) {
      fake.requests.length = 0;
      const result = await runKit({ env: { TOADIE_URL: fake.url }, args: entityIdArgs(id) });
      expect(result.code, result.stderr).toBe(0);
      expect(fake.requests[0].body).toContain(`"entity":{"id":${id}}`); // the id is a literal number in the body
      expect(JSON.parse(fake.requests[0].body).results[0].entity).toEqual({ id: Number(id) });
    }
    expect(execFileSync("sh", [reportPath, "--help"], { encoding: "utf8" })).toContain("--entity-id");
  }, 30_000);

  it("hands the key to curl on stdin only: never an argument, never the environment", async () => {
    for (const shell of SHELLS) {
      const out = freshDir();
      const result = await runKit({ shell, stubOut: out, env: { TOADIE_URL: "https://toadie.example.test" } });
      expect(result.code, result.stderr).toBe(0);
      const argv = readFileSync(join(out, "argv"), "utf8");
      expect(argv).not.toContain(KEY_MARK);
      expect(readFileSync(join(out, "env"), "utf8")).not.toContain(KEY_MARK);
      expect(readFileSync(join(out, "stdin"), "utf8")).toBe(`header = "Authorization: Bearer ${FAKE_KEY}"\n`);
      const args = argv.split("\n");
      expect(args.slice(0, 3)).toEqual(["-q", "--config", "-"]);
      expect(args).toContain("--noproxy");
      expect(args).toContain("localhost,127.0.0.1");
      expect(args).toContain("--max-filesize");
      expect(args).not.toContain("--location");
      expect(args.filter((arg) => /^-[A-Za-z]*L/.test(arg))).toEqual([]);
      expect(args.at(-2)).toBe("https://toadie.example.test/integration/conformance/v1/results");
      expect(readFileSync(join(out, "body"), "utf8")).not.toContain(KEY_MARK);
    }
  }, 30_000);

  const REFUSALS = [
    ["plain http to a lookalike host", { env: { TOADIE_URL: "http://localhost.evil.com" } }],
    ["plain http with userinfo", { env: { TOADIE_URL: "http://127.0.0.1@evil" } }],
    ["an upper-case http scheme", { env: { TOADIE_URL: "HTTP://example.com" } }],
    ["plain http to an IPv6 literal", { env: { TOADIE_URL: "http://[::1]:1" } }],
    ["plain http to a lookalike with a port", { env: { TOADIE_URL: "http://127.0.0.1.evil.com:8081" } }],
    ["plain http to localhost with a bad port", { env: { TOADIE_URL: "http://localhost:80a" } }],
    ["a non-http scheme", { env: { TOADIE_URL: "ftp://example.com" } }],
    ["https with userinfo", { env: { TOADIE_URL: "https://user:pw@example.com" } }],
    ["a URL with a query", { env: { TOADIE_URL: "https://example.com/?x=1" } }],
    ["no URL at all", { env: { TOADIE_URL: undefined } }],
    ["a key with a double quote", { env: { TOADIE_CONFORMANCE_KEY: `${FAKE_KEY}"x` } }],
    ["a key with a backslash", { env: { TOADIE_CONFORMANCE_KEY: `${FAKE_KEY}\\x` } }],
    ["a key with a space", { env: { TOADIE_CONFORMANCE_KEY: `${FAKE_KEY} x` } }],
    ["a key with a newline", { env: { TOADIE_CONFORMANCE_KEY: `${FAKE_KEY}\nheader = "X: y"` } }],
    ["a key with a tab", { env: { TOADIE_CONFORMANCE_KEY: `${FAKE_KEY}\tx` } }],
    ["a key with a non-ASCII character", { env: { TOADIE_CONFORMANCE_KEY: `${FAKE_KEY}é` } }],
    ["no key", { env: { TOADIE_CONFORMANCE_KEY: undefined } }],
    ["an empty key", { env: { TOADIE_CONFORMANCE_KEY: "" } }],
    ["both --repository and --blueprint", { args: [...BASE_ARGS, "--blueprint", "service"] }],
    ["both --repository and --identifier", { args: [...BASE_ARGS, "--identifier", "payments"] }],
    ["neither --repository nor --blueprint", { args: ["--rule", "ADR-0042", "--check", "chk-1", "--verdict", "pass", "--run-id", "r"] }],
    ["--blueprint without --identifier", { args: ["--rule", "ADR-0042", "--check", "chk-1", "--blueprint", "service", "--verdict", "pass", "--run-id", "r"] }],
    ["--entity-id and --repository", { args: [...BASE_ARGS, "--entity-id", "5"] }],
    ["--entity-id and --blueprint", { args: [...entityIdArgs("5"), "--blueprint", "service"] }],
    ["--entity-id and --identifier", { args: [...entityIdArgs("5"), "--identifier", "payments"] }],
    ["--entity-id with the whole identity", { args: [...entityIdArgs("5"), "--blueprint", "service", "--identifier", "payments"] }],
    ["all three forms", { args: [...BASE_ARGS, "--entity-id", "5", "--blueprint", "service", "--identifier", "payments"] }],
    ["an --entity-id of zero", { args: entityIdArgs("0") }],
    ["an --entity-id with a leading zero", { args: entityIdArgs("007") }],
    ["a non-numeric --entity-id", { args: entityIdArgs("12ab") }],
    ["a negative --entity-id", { args: entityIdArgs("-5") }],
    ["a fractional --entity-id", { args: entityIdArgs("1.5") }],
    ["an --entity-id with a plus sign", { args: entityIdArgs("+5") }],
    ["an --entity-id with an exponent", { args: entityIdArgs("1e2") }],
    ["an --entity-id with a space", { args: entityIdArgs("1 2") }],
    ["an --entity-id one past 2147483647", { args: entityIdArgs("2147483648") }],
    ["an --entity-id of eleven digits", { args: entityIdArgs("12345678901") }],
    ["a repeated --entity-id", { args: [...entityIdArgs("5"), "--entity-id", "5"] }],
    ["a repeated --rule", { args: [...BASE_ARGS, "--rule", "ADR-0099"] }],
    ["a repeated --verdict", { args: [...BASE_ARGS, "--verdict", "fail"] }],
    ["a repeated --url with the same value", { args: [...BASE_ARGS, "--url", "https://a.example.test", "--url", "https://a.example.test"] }],
    ["a --checked-at with a leading zero", { args: [...BASE_ARGS.slice(0, -1), "0123"] }],
    ["a --checked-at with letters", { args: [...BASE_ARGS.slice(0, -1), "12ab"] }],
    ["a negative --checked-at", { args: [...BASE_ARGS.slice(0, -1), "-5"] }],
    ["an unknown verdict", { args: [...BASE_ARGS.slice(0, 6), "--verdict", "maybe", "--run-id", "r"] }],
    ["a verdict spelled with a space", { args: [...BASE_ARGS.slice(0, 6), "--verdict", "not applicable", "--run-id", "r"] }],
    ["a verdict of na", { args: [...BASE_ARGS.slice(0, 6), "--verdict", "na", "--run-id", "r"] }],
    ["a missing --rule", { args: BASE_ARGS.slice(2) }],
    ["an option without a value", { args: [...BASE_ARGS, "--message"] }],
    ["an unknown option", { args: [...BASE_ARGS, "--frobnicate", "x"] }],
    ["a newline in the message", { args: [...BASE_ARGS, "--message", "one\ntwo"] }],
    ["a control character in the evidence", { args: [...BASE_ARGS, "--evidence", "https://x.example.com/\u0007"] }],
    ["a non-ASCII message", { args: [...BASE_ARGS, "--message", "café"] }],
    ["a run id with a space", { args: [...BASE_ARGS.slice(0, 8), "--run-id", "a b"] }],
    ["a run id over 128 characters", { args: [...BASE_ARGS.slice(0, 8), "--run-id", "r".repeat(129)] }],
    ["no run id outside CI", { args: NO_RUN_ID_ARGS }],
  ];

  it("refuses bad input with exit 3 before curl ever runs", async () => {
    for (const shell of SHELLS) {
      for (const [name, options] of REFUSALS) {
        const out = freshDir();
        const result = await runKit({ shell, stubOut: out, env: { TOADIE_URL: "https://toadie.example.test" }, ...options, ...(options.env ? { env: { TOADIE_URL: "https://toadie.example.test", ...options.env } } : {}) });
        expect(result.code, `${name} under ${shell}: ${result.stdout}${result.stderr}`).toBe(3);
        expect(existsSync(join(out, "argv")), `${name} under ${shell}: curl must never run`).toBe(false);
      }
    }
    expect(readdirSync(scratch).filter((name) => name.startsWith("toadie-report."))).toEqual([]);
  }, 60_000);

  it("still accepts the local http forms and a leading --checked-at of exactly 0", async () => {
    answer = { status: 200, headers: { "Content-Type": "application/json" }, body: rowAnswer("ACCEPTED") };
    for (const base of [fake.url, fake.url.replace("127.0.0.1", "localhost")]) {
      const result = await runKit({ env: { TOADIE_URL: base }, args: [...BASE_ARGS.slice(0, -1), "0"] });
      expect(result.code, `${base}: ${result.stderr}`).toBe(0);
    }
  }, 30_000);

  it("runs the action's script with hostile input as plain values, never as options or commands", async () => {
    const actionDir = freshDir();
    copyFileSync(reportPath, join(actionDir, "report.sh")); // deliberately not executable: the action runs it with sh
    const runScript = join(actionDir, "run.sh");
    writeFileSync(runScript, step.run);
    const hostileMessage = "ok --url https://attacker.example";
    const hostileRule = "$(touch " + join(actionDir, "pwned") + ")`touch " + join(actionDir, "pwned2") + "`";
    const out = freshDir();
    const inputs = {
      INPUT_URL: "https://toadie.example.test",
      INPUT_RULE: hostileRule,
      INPUT_CHECK: "chk-1",
      INPUT_VERDICT: "pass",
      INPUT_REPOSITORY: REPOSITORY,
      INPUT_BLUEPRINT: "",
      INPUT_IDENTIFIER: "",
      INPUT_ENTITY_ID: "",
      INPUT_EVIDENCE: "",
      INPUT_MESSAGE: hostileMessage,
      INPUT_RUN_ID: "run-9",
      GITHUB_ACTION_PATH: actionDir,
    };
    for (const shell of SHELLS) {
      const result = await runKit({ shell, script: runScript, args: [], stubOut: out, env: inputs });
      expect(result.code, `${shell}: ${result.stdout}${result.stderr}`).toBe(0);
      const argv = readFileSync(join(out, "argv"), "utf8");
      expect(argv.trimEnd().split("\n").at(-1)).toBe("https://toadie.example.test/integration/conformance/v1/results");
      expect(argv).not.toContain("attacker.example");
      const body = JSON.parse(readFileSync(join(out, "body"), "utf8"));
      expect(body.results[0].message).toBe(hostileMessage);
      expect(body.results[0].rule).toBe(hostileRule);
      expect(body.runId).toBe("run-9");
      expect(existsSync(join(actionDir, "pwned"))).toBe(false);
      expect(existsSync(join(actionDir, "pwned2"))).toBe(false);
    }
  }, 30_000);

  it("lets an entity id replace the action's repository default, exactly as a blueprint or an identifier does", async () => {
    const actionDir = freshDir();
    copyFileSync(reportPath, join(actionDir, "report.sh"));
    const runScript = join(actionDir, "run.sh");
    writeFileSync(runScript, step.run);
    expect(action.inputs["entity-id"].required).toBe(false);
    expect(action.inputs["entity-id"].default).toBe("");
    const inputs = {
      INPUT_URL: "https://toadie.example.test",
      INPUT_RULE: "ADR-0042",
      INPUT_CHECK: "chk-1",
      INPUT_VERDICT: "pass",
      INPUT_REPOSITORY: REPOSITORY, // the action's default, set by the workflow's own repository
      INPUT_BLUEPRINT: "",
      INPUT_IDENTIFIER: "",
      INPUT_ENTITY_ID: "42",
      INPUT_EVIDENCE: "",
      INPUT_MESSAGE: "",
      INPUT_RUN_ID: "run-id-form",
      GITHUB_ACTION_PATH: actionDir,
    };
    for (const shell of SHELLS) {
      const out = freshDir();
      const result = await runKit({ shell, script: runScript, args: [], stubOut: out, env: inputs });
      expect(result.code, `${shell}: ${result.stdout}${result.stderr}`).toBe(0);
      const argv = readFileSync(join(out, "argv"), "utf8");
      expect(argv).not.toContain(REPOSITORY);
      expect(JSON.parse(readFileSync(join(out, "body"), "utf8")).results[0].entity).toEqual({ id: 42 });
      // Without an id the repository default still applies.
      const plainOut = freshDir();
      const plain = await runKit({ shell, script: runScript, args: [], stubOut: plainOut, env: { ...inputs, INPUT_ENTITY_ID: "" } });
      expect(plain.code, `${shell}: ${plain.stdout}${plain.stderr}`).toBe(0);
      expect(JSON.parse(readFileSync(join(plainOut, "body"), "utf8")).results[0].entity).toEqual({ repository: REPOSITORY });
    }
    // A hostile id value is passed as one argument and refused by the script, never run.
    const hostileOut = freshDir();
    const hostile = await runKit({ script: runScript, args: [], stubOut: hostileOut, env: { ...inputs, INPUT_ENTITY_ID: "1; touch pwned" } });
    expect(hostile.code).toBe(3);
    expect(existsSync(join(hostileOut, "argv"))).toBe(false);
  }, 30_000);
});
