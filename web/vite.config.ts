import { execSync } from 'node:child_process'
import { defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'

function git(args: string): string {
  try {
    return execSync(`git ${args}`, { stdio: ['ignore', 'pipe', 'ignore'] }).toString().trim()
  } catch {
    return ''
  }
}

// Build stamp shown by src/components/VersionStamp.tsx. Env vars win so the Docker
// build (whose worktree never matches the index — a `git status` dirty check there
// would always be a false positive) and CI can inject exact values; local builds
// fall back to git, marking uncommitted state with "+dirty".
const sha = git('rev-parse --short HEAD')
const commit =
  process.env.GIT_SHA || (sha ? (git('status --porcelain') ? `${sha}+dirty` : sha) : 'unknown')
const commitTime = process.env.GIT_COMMIT_TIME || git('log -1 --format=%cI') || ''

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  define: {
    __APP_COMMIT__: JSON.stringify(commit),
    __APP_COMMIT_TIME__: JSON.stringify(commitTime),
  },
  server: {
    // 5174 (not Vite's 5173 default) so Toadie's dev server can run beside Lettuce's.
    port: 5174,
    proxy: {
      '/api': 'http://localhost:8081',
    },
  },
  // The dagre layout worker (src/utils/graphLayoutWorker.ts) is a same-origin ES-module chunk:
  // `script-src 'self'` allows it, an inline/`blob:` worker (`?worker&inline`) would not.
  worker: {
    format: 'es',
  },
  build: {
    rolldownOptions: {
      output: {
        codeSplitting: {
          groups: [
            // Groups capture their transitive deps too; keeping React (+scheduler) in its own
            // high-priority chunk stops future lazy-loaded feature chunks from swallowing it
            // and importing it eagerly everywhere.
            {
              name: 'react',
              test: /node_modules[\\/](?:react|react-dom|scheduler)[\\/]/,
              priority: 10,
            },
            // The entity query bar (phase 7, v2.0.0) pulls in CodeMirror on both the Entity
            // graph and Entity hierarchy lazy pages — one shared chunk instead of duplicating
            // it (and its small transitive deps, style-mod for CSS-in-JS and w3c-keyname for
            // keybinding lookup) into both.
            {
              name: 'codemirror',
              test: /node_modules[\\/](?:@codemirror|@lezer|style-mod|w3c-keyname)[\\/]/,
              priority: 10,
            },
            // react-markdown (and its transitive parser deps) is used by the lazy Changelog page
            // and, since 2.43.0, by the lazy rule-instructions renderer: one shared chunk, so the
            // Attest dialog does not download the Changelog page's chunk (with its GFM/emoji
            // plugins) just to reach the parser, and the Changelog does not duplicate it.
            {
              name: 'markdown',
              test: /node_modules[\\/]react-markdown[\\/]/,
              priority: 5,
            },
          ],
        },
      },
    },
  },
  test: {
    globals: true,
    environment: 'happy-dom',
    setupFiles: ['./src/test/setup.ts'],
    css: true,
    coverage: {
      provider: 'v8',
      reporter: ['text', 'html', 'json-summary'],
      include: ['src/**/*.{ts,tsx}'],
      exclude: [
        'src/api/schema.ts',
        'src/**/*.test.{ts,tsx}',
        'src/test/**',
        'src/main.tsx',
        'src/vite-env.d.ts',
        '**/*.d.ts',
      ],
      // Floors set just below current measured coverage so they gate regressions without
      // blocking unrelated work. Raise as coverage improves.
      // (2026-10-06 checkup re-measure after the Tier 1 coverage tests: actuals lines 97.79 / statements 95.82 / functions 94.36 / branches 92.40)
      thresholds: {
        lines: 97,
        statements: 95,
        functions: 92,
        branches: 91,
      },
    },
  },
})
