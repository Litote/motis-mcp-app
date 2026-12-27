// Bundles the MCP App page of the tools into a single self-contained HTML file (dist/app.html): hosts load it from a
// ui:// resource, without access to other files. One page for all the tools, its views loaded by src/main.ts: the hosts
// limit the size of all the views of an app, each one bundling the libraries again.
import { rename } from "node:fs/promises";
import { build } from "vite";
import { viteSingleFile } from "vite-plugin-singlefile";

const bundle = (options) => build({
  configFile: false,
  root: "src",
  logLevel: "warn",
  plugins: [viteSingleFile()],
  build: {
    outDir: "../dist",
    ...options,
    rollupOptions: { input: "src/app.html" },
  },
});

// Not minified, for Claude only (AppViews in core/): its directory review must read the code of the page (no "scrambled"
// code), under 2 MB. Built first, as each bundle is named after its input.
await bundle({ minify: false, emptyOutDir: true });
await rename("dist/app.html", "dist/app-readable.html");
await bundle({ emptyOutDir: false });
console.log("built dist/app.html, dist/app-readable.html");
