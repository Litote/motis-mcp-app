// Bundles the MCP App page of the tools into a single self-contained HTML file (dist/app.html): hosts load it from a
// ui:// resource, without access to other files. One page for all the tools, its views loaded by src/main.ts: the hosts
// limit the size of all the views of an app, each one bundling the libraries again.
import { build } from "vite";
import { viteSingleFile } from "vite-plugin-singlefile";

await build({
  configFile: false,
  root: "src",
  logLevel: "warn",
  plugins: [viteSingleFile()],
  build: {
    outDir: "../dist",
    // Not minified: the Claude directory review must read the code of the page (no "scrambled" code), under 2 MB.
    minify: false,
    emptyOutDir: true,
    rollupOptions: { input: "src/app.html" },
  },
});
console.log("built dist/app.html");
