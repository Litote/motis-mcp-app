import { createRequire } from "node:module";
import type { Connect, Plugin } from "vite";
import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";
import en from "./src/locales/en.json" with { type: "json" };
import { exampleLanguages, homeExamples } from "./src/homeExamples";
import { VIEWS, permalink } from "./src/viewer/views";

const { buildSandboxCsp } = createRequire(import.meta.url)("./sandbox-csp.cjs") as {
  buildSandboxCsp: (cspJson: string) => string;
};

/**
 * Dev and preview servers: set the CSP header of sandbox.html from its `csp` query parameter, as the CloudFront Function
 * and nginx (web/Dockerfile) do. The sandbox is opened on http://127.0.0.1:5173 while the app runs on
 * http://localhost:5173: two origins.
 */
function sandboxCsp(): Plugin {
  const middleware: Connect.NextHandleFunction = (req, res, next) => {
    const url = new URL(req.url ?? "/", "http://localhost");
    if (url.pathname === "/sandbox.html") {
      res.setHeader("Content-Security-Policy", buildSandboxCsp(url.searchParams.get("csp") ?? ""));
      res.setHeader("Cache-Control", "no-store");
    }
    next();
  };
  return {
    name: "sandbox-csp",
    configureServer(server) {
      server.middlewares.use(middleware);
    },
    configurePreviewServer(server) {
      server.middlewares.use(middleware);
    },
  };
}

/** Name of the instance given to the build (SITE_TITLE): in the HTML of index.html and as the default of the app. */
const SITE_TITLE = process.env.SITE_TITLE?.trim() || "MOTIS explorer";

const DESCRIPTION =
  "Ask an AI about public transport worldwide: journeys, departure boards, real time and maps, from open data (Transitous).";

const escapeAttribute = (value: string) => value.replaceAll("&", "&amp;").replaceAll('"', "&quot;").replaceAll("<", "&lt;");

/**
 * The top of the home page in the HTML itself (in English), replaced by the app when it renders: what the search engines
 * and the link previews read before or without the JavaScript, the same texts and classes as the home of App.tsx.
 */
export function staticHome(title: string): string {
  const text = (key: keyof typeof en) => escapeAttribute(en[key]);
  return `<div class="login">
        <h1 class="home-title"><img class="home-logo" src="/logo.svg" alt="" width="40" height="40" /><span>${escapeAttribute(title)}</span></h1>
        <p class="home-tagline">${text("home.tagline")}</p>
        <p>${text("home.intro.before")}<a href="https://transitous.org/">Transitous</a>${text("home.intro.and")}<a href="https://github.com/motis-project/motis">MOTIS</a>${text("home.intro.after")}</p>
        <p class="login-legal"><a href="https://github.com/Litote/motis-mcp-app">${text("legal.source")}</a></p>
      </div>`;
}

/**
 * The links of the profiles of the instance (SITE_ME, URLs separated by spaces or commas, e.g. its Mastodon bot
 * https://mastodon.social/@errance): `rel="me"` in the HTML, so that the profile shows the site as verified.
 */
export function meLinks(profiles: string | undefined): string[] {
  return (profiles ?? "")
    .split(/[\s,]+/)
    .filter((url) => /^https:\/\/\S+$/.test(url))
    .map((url) => `<link rel="me" href="${escapeAttribute(url)}" />`);
}

/**
 * robots.txt: everything may be crawled but the MCP endpoint (/mcp, /mcp/<host>: a GET is refused there, 405), its Glama
 * claim (/mcp/.well-known/) still allowed; with the public URL of the instance, its sitemap.
 */
export function robotsTxt(siteUrl: string | undefined): string {
  return `User-agent: *\nAllow: /\nDisallow: /mcp\nAllow: /mcp/.well-known/\n${siteUrl ? `\nSitemap: ${siteUrl}/sitemap.xml\n` : ""}`;
}

/**
 * The pages of the examples of the home page, in each language. As their canonical URL, written by the server
 * (ViewPages.kt): without language in English.
 */
const exampleUrls = (siteUrl: string): string[] =>
  exampleLanguages().flatMap((language) =>
    Object.entries(homeExamples(language)).map(([view, { args }]) => permalink(siteUrl, view, args, language === "en" ? undefined : language)),
  );

/**
 * sitemap.xml: the home page, the pages of the views shown in the navigation (their empty form), the results of the
 * examples of the home page ([exampleUrls]), the pages telling how to embed the views and how to ask the bot and, with the legal pages of the instance (SITE_LEGAL_PAGES), those pages and the ones
 * of the web chat, of the connector for Claude and of the Mastodon bot (web/public/chat/, apps/, bot/, written for errance.litote.org
 * as the legal pages).
 */
export function sitemapXml(siteUrl: string, legalPages = false): string {
  const views = Object.entries(VIEWS)
    .filter(([, view]) => view.listed)
    .map(([name]) => `/v/${name}`);
  const legal = legalPages ? ["/apps/claude.html", "/apps/privacy.html", "/apps/terms.html", "/bot/privacy.html", "/bot/terms.html", "/chat/privacy.html", "/privacy.html", "/terms.html"] : [];
  const pages = ["/", ...views, "/v/embed", "/v/bot", ...legal].map((path) => siteUrl + path);
  const urls = [...pages, ...exampleUrls(siteUrl)]
    .map((url) => `  <url><loc>${escapeAttribute(url)}</loc></url>`)
    .join("\n");
  return `<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
${urls}
</urlset>
`;
}

/**
 * The structured data of the home page (JSON-LD, schema.org): the site and the web app, free, of the instance at
 * [siteUrl]. In a script element: its `<` written \u003c, so that no text closes the element.
 */
export function homeJsonLd(siteUrl: string, title: string): string {
  const url = `${siteUrl}/`;
  const data = {
    "@context": "https://schema.org",
    "@graph": [
      { "@type": "WebSite", "@id": `${url}#website`, url, name: title, description: DESCRIPTION },
      {
        "@type": "WebApplication",
        "@id": `${url}#app`,
        url,
        name: title,
        description: DESCRIPTION,
        applicationCategory: "TravelApplication",
        operatingSystem: "Any",
        browserRequirements: "Requires JavaScript",
        isAccessibleForFree: true,
        offers: { "@type": "Offer", price: "0", priceCurrency: "EUR" },
        image: `${siteUrl}/social-preview.png`,
        sourceOrganization: { "@type": "Organization", name: "Litote", url: "https://github.com/Litote" },
        license: "https://www.gnu.org/licenses/agpl-3.0.html",
      },
    ],
  };
  return `<script type="application/ld+json">${JSON.stringify(data).replaceAll("<", "\\u003c")}</script>`;
}

/**
 * The description of index.html, and its link previews (Open Graph, Twitter card) when the build is given the public URL
 * of the instance: SITE_URL (e.g. https://errance.litote.org), and SITE_TITLE for its name. The crawlers of the social
 * networks do not run the JavaScript that reads config.json, hence a build-time setting. Also the top of the home page
 * in the HTML (staticHome), robots.txt and, with the public URL, sitemap.xml (with the legal pages when SITE_LEGAL_PAGES
 * is true) and the structured data of the home page (homeJsonLd).
 */
function socialMeta(): Plugin {
  const siteUrl = process.env.SITE_URL?.trim().replace(/\/+$/, "");
  const legalPages = process.env.SITE_LEGAL_PAGES?.trim() === "true";
  return {
    name: "social-meta",
    transformIndexHtml: {
      order: "post",
      handler(html, ctx) {
        if (ctx.path !== "/index.html") return html;
        const meta = (attribute: string, key: string, content: string) =>
          `<meta ${attribute}="${key}" content="${escapeAttribute(content)}" />`;
        const tags = [meta("name", "description", DESCRIPTION), ...meLinks(process.env.SITE_ME)];
        if (siteUrl) {
          tags.push(
            `<link rel="canonical" href="${escapeAttribute(siteUrl)}/" />`,
            meta("property", "og:type", "website"),
            meta("property", "og:site_name", SITE_TITLE),
            meta("property", "og:title", SITE_TITLE),
            meta("property", "og:description", DESCRIPTION),
            meta("property", "og:url", `${siteUrl}/`),
            meta("property", "og:image", `${siteUrl}/social-preview.png`),
            meta("property", "og:image:width", "1280"),
            meta("property", "og:image:height", "640"),
            meta("property", "og:image:alt", "A journey from Paris to Frankfurt: the connections, the map and the itinerary"),
            meta("name", "twitter:card", "summary_large_image"),
            homeJsonLd(siteUrl, SITE_TITLE),
          );
        }
        const withTitle = html.replace(/<title>[^<]*<\/title>/, `<title>${escapeAttribute(SITE_TITLE)}</title>`);
        return withTitle
          .replace("</title>", `</title>\n    ${tags.join("\n    ")}`)
          .replace('<div id="root"></div>', `<div id="root">\n      ${staticHome(SITE_TITLE)}\n    </div>`);
      },
    },
    generateBundle() {
      this.emitFile({ type: "asset", fileName: "robots.txt", source: robotsTxt(siteUrl) });
      if (siteUrl) this.emitFile({ type: "asset", fileName: "sitemap.xml", source: sitemapXml(siteUrl, legalPages) });
    },
  };
}

export default defineConfig({
  plugins: [react(), sandboxCsp(), socialMeta()],
  // import.meta.env.SITE_TITLE for DEFAULT_TITLE of src/config.ts: the name of the HTML until config.json is loaded
  envPrefix: ["VITE_", "SITE_TITLE"],
  // the images of the views (share panel of viewer.html) from the local MCP server
  server: { host: "127.0.0.1", port: 5173, strictPort: true, proxy: { "/img": "http://localhost:3001" } },
  // same origins as the dev server: the built public/config.json applies
  // and the pages /v of the views (their script, /viewer/viewer.js, is in the build)
  preview: { host: "127.0.0.1", port: 5173, strictPort: true, proxy: { "/img": "http://localhost:3001", "/v/": "http://localhost:3001" } },
  // the worker of the model in the browser (browserModel/worker.ts): an ES module, as it is started
  worker: { format: "es" },
  build: {
    rolldownOptions: {
      // viewer: the views without an assistant, loaded by the pages /v of the server at a stable path (its CSS inlined)
      input: { index: "index.html", sandbox: "sandbox.html", viewer: "src/viewer/main.tsx" },
      output: {
        entryFileNames: (chunk) => (chunk.name === "viewer" ? "viewer/viewer.js" : "assets/[name]-[hash].js"),
        // libraries in their own chunks: cached across deployments of the app code
        codeSplitting: {
          // a group must not pull the modules it depends on (Vite preload helper…), they stay in the shared chunks
          includeDependenciesRecursively: false,
          groups: [
            { name: "react", test: /node_modules[\\/](react|react-dom|scheduler)[\\/]/, priority: 40 },
            // AppBridge: loaded with the first view
            { name: "mcp-apps", test: /node_modules[\\/]@modelcontextprotocol[\\/]ext-apps[\\/]/, priority: 35 },
            // with src/zod-config.ts, which sets the global configuration of zod before zod is evaluated in this chunk
            // @opentelemetry: used by the client too; left to the last group, the pages /v would load the libraries of the chat
            { name: "mcp", test: /node_modules[\\/](@modelcontextprotocol|@opentelemetry|zod|pkce-challenge|eventsource)|src[\\/]zod-config\.ts$/, priority: 30 },
            {
              name: "markdown",
              test: /node_modules[\\/](react-markdown|remark-|rehype-|micromark|mdast-|hast-|unified|unist-|vfile|property-information|decode-named|character-|ccount|markdown-table|zwitch|trim-lines|longest-streak|html-url-attributes|space-separated|comma-separated|style-to-|inline-style-parser|estree-util|devlop|bail|trough|is-plain-obj|extend|escape-string-regexp)/,
              priority: 20,
            },
            { name: "assistant-ui", test: /node_modules[\\/]/, priority: 10 },
          ],
        },
      },
    },
  },
  test: {
    environment: "node",
    setupFiles: ["src/test-setup.ts"],
    coverage: {
      provider: "v8",
      include: ["src/**/*.{ts,tsx}"],
      exclude: ["src/**/*.test.{ts,tsx}", "src/test-setup.ts"],
      // lcov for SonarCloud, with paths from the root of the repository
      reporter: ["text-summary", ["lcov", { projectRoot: ".." }]],
    },
  },
});
