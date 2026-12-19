# syntax=docker/dockerfile:1

# ── Stage 1: build the React SPA ──────────────────────────────────────────────
# Both build stages run on the BUILD platform (--platform=$BUILDPLATFORM) because they produce
# platform-independent artifacts: web/dist (static assets) and the installDist JARs. A multi-arch
# build (linux/amd64 + linux/arm64) therefore compiles each once, natively; only the runtime stage's
# RUN instructions can need emulation.
FROM --platform=$BUILDPLATFORM node:26-alpine@sha256:6bd9ab43c0ec0190ca7b2d193906cb8b7edf6e7f4afa43ddeccd6452710bffb5 AS web
RUN apk add --no-cache git
WORKDIR /web
# Install deps first for layer caching. --legacy-peer-deps per web/ README
# (openapi-typescript declares TS ^5 while the scaffold uses TS 6).
COPY web/package.json web/package-lock.json ./
RUN npm ci --legacy-peer-deps
COPY web/ ./
# .git is copied last so a new commit only busts the build layer, and the version
# stamp is computed explicitly here: the vite config's `git status` dirty check
# would always be a false positive in this stage (the worktree is just web/).
COPY .git .git
# schema.ts is committed, so `vite build` needs no running server / gen:api.
RUN GIT_SHA=$(git rev-parse --short HEAD) \
    GIT_COMMIT_TIME=$(git log -1 --format=%cI) \
    npm run build

# ── Stage 2: build the server distribution ────────────────────────────────────
# Pinned to the mise.toml build (temurin-21.0.13.1+2.0.LTS → the Docker Hub tag 21.0.13.1_2), not a
# floating "21-jdk" tag that can drift between pulls.
# The runtime-stage JRE below must stay on the same 21.0.13 update (infrastructure.test.js), but may
# run a later respin ahead.
# Every FROM is also pinned by multi-arch index digest (tag@sha256:...): the tag stays readable
# and Dependabot's docker ecosystem bumps tag and digest together.
FROM --platform=$BUILDPLATFORM eclipse-temurin:21.0.13.1_2-jdk@sha256:c861c938f5ca89b5f2c22ac53d1dc270a1b029bace4fbccb6aa7966d569656d0 AS server
WORKDIR /src
# Copy build scripts + wrapper first so the Gradle distribution download caches.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/ gradle/
# A download can fail for a moment (the distribution, the plugin portal, Maven Central), so both Gradle
# steps get four attempts spread over two minutes (an outage of the plugin portal outlasted three within
# one minute, CI run 50529788705). A retry keeps what the attempt before it fetched, and every attempt
# verifies the same checksums.
RUN for attempt in 1 2 3 4; do \
        ./gradlew --version --no-daemon && exit 0; \
        echo "Gradle attempt $attempt of 4 failed" >&2; \
        [ "$attempt" = 4 ] || sleep $((attempt * 20)); \
    done; exit 1
# Module build files + the dependency lockfiles (locking is ON — a missing lockfile fails the
# resolution, which is the point), then sources.
COPY gradle.lockfile settings-gradle.lockfile buildscript-gradle.lockfile ./
COPY core/build.gradle.kts core/gradle.lockfile core/buildscript-gradle.lockfile core/
COPY server/build.gradle.kts server/gradle.lockfile server/buildscript-gradle.lockfile server/
COPY core/src/ core/src/
COPY server/src/ server/src/
# installDist keeps every dependency as its own JAR, so Flyway's ServiceLoader
# plugin discovery works exactly as under `:server:run` (a fat JAR collapses the
# duplicate META-INF/services descriptors and breaks Flyway at startup).
RUN for attempt in 1 2 3 4; do \
        ./gradlew :server:installDist --no-daemon && exit 0; \
        echo "Gradle attempt $attempt of 4 failed" >&2; \
        [ "$attempt" = 4 ] || sleep $((attempt * 20)); \
    done; exit 1

# ── Stage 3: runtime ──────────────────────────────────────────────────────────
# Same Temurin build as the JDK stage (mise.toml and jvmToolchain(21)), tag-and-digest-pinned. When
# the OS-layer scan goes red, move to the newest clean base for this update (a new digest or a later
# respin tag, which may run ahead of the JDK stage), never a runtime-only jump to a later update,
# never an ignore file.
FROM eclipse-temurin:21.0.13.1_2-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b AS runtime
# Ubuntu USN-9730-1 fixes CVE-2026-136270 (libc6 and its companions), and login.defs and passwd fix
# CVE-2026-150246. Remove this layer when a clean Temurin base ships.
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends --only-upgrade \
        libc6=2.43-2ubuntu2.8 libc-bin=2.43-2ubuntu2.8 \
        libc-gconv-modules-extra=2.43-2ubuntu2.8 locales=2.43-2ubuntu2.8 \
        login.defs=1:4.17.4-2ubuntu3.2 passwd=1:4.17.4-2ubuntu3.2 \
    && rm -rf /var/lib/apt/lists/*
# Non-root runtime user: the base image's default user is root, and the application never
# needs to bind a privileged port (8081) or write outside its own install directory. Created
# BEFORE the COPYs so `--chown` sets ownership in the copy layers themselves — a trailing
# `chown -R` would duplicate the whole install into one more layer under overlay2.
RUN useradd --uid 10001 --user-group --home-dir /app --no-create-home --shell /usr/sbin/nologin app
WORKDIR /app
COPY --chown=app:app --from=server /src/server/build/install/server/ ./
COPY --chown=app:app --from=web /web/dist web
USER app
ENV WEB_STATIC_DIR=/app/web
# The shipped image runs in production mode: the JWT-secret and seed-password fail-closed
# checks are active, and HSTS + HTTPS redirect are on. Local demos (docker-compose.yaml)
# explicitly override this back to true.
ENV KTOR_DEVELOPMENT=false
# No outbound email unless the deployment opts in: a real deployment sets
# MAIL_TRANSPORT=smtp with real SMTP_* settings (production mode refuses `log`).
ENV MAIL_TRANSPORT=disabled
# glibc malloc otherwise keeps up to 8 x cores arenas, and each of the ~100 JVM threads pins its own
# 2 MiB; two arenas bound that native memory. Measurements: .claude/docs/security.md "Entity read
# memory budget" (Heap layout).
ENV MALLOC_ARENA_MAX=2
# The build identity the telemetry sampler records beside the process (`telemetry_processes.build_version`/`build_commit`,
# observability.md "Telemetry"). Empty by default (a plain `docker build` or `docker compose up --build` leaves them unset and the
# columns null); pass `--build-arg TOADIE_BUILD_VERSION=... --build-arg TOADIE_BUILD_COMMIT=...` to stamp them. Declared after
# every COPY and RUN of the stage on purpose: an ARG value change only invalidates the layers after it, never the COPY layers above.
ARG TOADIE_BUILD_VERSION=""
ARG TOADIE_BUILD_COMMIT=""
ENV TOADIE_BUILD_VERSION=$TOADIE_BUILD_VERSION \
    TOADIE_BUILD_COMMIT=$TOADIE_BUILD_COMMIT
EXPOSE 8081
# Plain `docker run` gets a health status too. docker-compose.yaml keeps its explicit copy of this
# check (development mode, no redirect); Kubernetes ignores HEALTHCHECK and uses the probes in
# k8s/app-deployment.yaml. The -jre base ships curl.
# The image runs production mode, where HttpsRedirect answers a plain-HTTP request with a 301 and
# `curl --fail` treats a 3xx as success, so a bare probe would stay green whatever the database
# does. X-Forwarded-Proto: https marks the probe as already secure, but the app honours it ONLY
# with HTTP_BEHIND_PROXY=true (plugins/Http.kt) - which any real deployment behind its TLS
# terminator sets. So the check demands exactly 200: without that setting the 301 makes the
# container unhealthy (it cannot serve a browser either), and with it /readyz's DB round-trip
# decides (503 while PostgreSQL is away).
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=12 CMD test "$(curl --silent --max-time 2 --output /dev/null --write-out '%{http_code}' --header 'X-Forwarded-Proto: https' http://localhost:8081/readyz)" = 200 || exit 1
ENTRYPOINT ["/app/bin/server"]
