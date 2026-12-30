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
    // 5183 (not Vite's 5173 default) so Hypatia's dev server can run beside Lettuce's.
    port: 5183,
    fs: {
      // Besides this folder only the contract, which `src/utils/limits.test.ts` reads. Vite lets an import through by itself only when
      // it has just processed the importing file, and Vitest keeps processed files: without this a changed contract is refused.
      allow: ['.', '../server/src/main/resources/openapi'],
    },
    proxy: {
      '/api': 'http://localhost:8092',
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
            // CodeMirror (the query editor) and its small transitive deps (style-mod for
            // CSS-in-JS, w3c-keyname for keybinding lookup): one shared chunk instead of being
            // duplicated into every lazy page that mounts an editor.
            {
              name: 'codemirror',
              test: /node_modules[\\/](?:@codemirror|@lezer|style-mod|w3c-keyname)[\\/]/,
              priority: 10,
            },
            // react-markdown (and its transitive parser deps) is used by the lazy Changelog page:
            // its own chunk, so the GFM/emoji plugins never ride the main bundle.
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
    // The default of 5 s fails long tests of whole pages on a busy machine; what one of them waits for has a shorter limit (setup.ts).
    testTimeout: 20_000,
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
      // (2026-12-15 re-measure of the foundation shell: actuals lines 96.46 / statements 93.71 / functions 91.74 / branches 89.03)
      thresholds: {
        lines: 96,
        statements: 93,
        functions: 91,
        branches: 88,
      },
    },
  },
})
