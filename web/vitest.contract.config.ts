import { defineConfig } from "vitest/config";

/** Contract with OpenRouter (contract/openrouter.contract.ts): `npm run contract`, never in the unit tests. */
export default defineConfig({
  test: {
    environment: "node",
    include: ["contract/**/*.contract.ts"],
    setupFiles: ["src/test-setup.ts"],
    // one model call is up to a minute with a free model
    testTimeout: 120_000,
  },
});
