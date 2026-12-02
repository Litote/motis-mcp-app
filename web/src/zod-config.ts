// zod (used by the MCP SDK) probes `Function("")` to choose its JIT parser: under the CSP of the page
// (script-src 'self', no 'unsafe-eval') the probe is caught, but the browser still logs a violation.
// jitless skips the probe. Imported first by the entry points, before any schema is parsed.
import { config } from "zod/v4/core";

config({ jitless: true });
