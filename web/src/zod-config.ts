// zod (used by the MCP SDK) probes `Function("")` to choose its JIT parser: under the CSP of the page
// (script-src 'self', no 'unsafe-eval') the probe is caught, but the browser still logs a violation.
// jitless skips the probe. zod reads its configuration from this global when it loads: set here without
// importing zod, so that it is set before the chunk of zod and of the MCP SDK, whose schemas are built
// (and the probe made) when it loads, is evaluated.
declare global {
  var __zod_globalConfig: { jitless?: boolean } | undefined;
}

globalThis.__zod_globalConfig = { ...globalThis.__zod_globalConfig, jitless: true };

export {};
