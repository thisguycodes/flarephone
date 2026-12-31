import { cloudflareTest } from '@cloudflare/vitest-plugin'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  test: { testTimeout: 20_000 },
  plugins: [
    cloudflareTest({
      main: './test/local.ts',
      remoteBindings: false,
      wrangler: { configPath: './wrangler.jsonc' },
    }),
  ],
})
