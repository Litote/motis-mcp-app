import { defineConfig } from "vitest/config";

// the dates of the cases are told in the time zone of the user given to the model, as in the evaluation
process.env.TZ = "Europe/Paris";

/** Fine-tuning data (eval/finetune/generate.gen.ts): `npm run gen`, never in the unit tests. */
export default defineConfig({
  test: {
    environment: "node",
    include: ["eval/**/*.gen.ts"],
    setupFiles: ["src/test-setup.ts"],
    testTimeout: 6 * 60 * 60_000,
  },
});
