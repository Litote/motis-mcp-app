import { describe, expect, it } from "vitest";
import { exampleLanguages, homeExamples } from "./homeExamples";
import { homeJsonLd, meLinks, robotsTxt, sitemapXml, staticHome } from "../vite.config";

describe("files for the search engines (vite.config.ts)", () => {
  it("puts the top of the home page in the HTML, with the instance title and the author of the source", () => {
    const html = staticHome("Errance & co");
    expect(html).toContain("<h1 class=\"home-title\">");
    expect(html).toContain("<span>Errance &amp; co</span>");
    expect(html).toContain("Public transport worldwide");
    expect(html).toContain("Source code (AGPL, Litote)");
  });

  it("lets everything be crawled but the MCP endpoint, with the sitemap when the public URL is known", () => {
    expect(robotsTxt(undefined)).toBe("User-agent: *\nAllow: /\nDisallow: /mcp\nAllow: /mcp/.well-known/\n");
    expect(robotsTxt("https://errance.litote.org")).toContain("Sitemap: https://errance.litote.org/sitemap.xml");
  });

  it("links the profiles of the instance with rel=me, for their verified link", () => {
    expect(meLinks(undefined)).toEqual([]);
    expect(meLinks("https://mastodon.social/@errance, https://example.social/@a\"b http://insecure.example/@c")).toEqual([
      '<link rel="me" href="https://mastodon.social/@errance" />',
      '<link rel="me" href="https://example.social/@a&quot;b" />',
    ]);
  });

  it("lists the home page, the pages of the listed views and the help pages in the sitemap", () => {
    const sitemap = sitemapXml("https://errance.litote.org");
    const urls = [...sitemap.matchAll(/<loc>([^<]*)<\/loc>/g)].map((match) => match[1]);
    expect(urls.slice(0, 8)).toEqual([
      "https://errance.litote.org/",
      "https://errance.litote.org/v/departures",
      "https://errance.litote.org/v/journey",
      "https://errance.litote.org/v/area",
      "https://errance.litote.org/v/reach",
      "https://errance.litote.org/v/rentals",
      "https://errance.litote.org/v/embed",
      "https://errance.litote.org/v/bot",
    ]);
  });

  it("lists the examples of the home page in each language in the sitemap, at their canonical URL", () => {
    const sitemap = sitemapXml("https://errance.litote.org");
    // as the server writes it (ViewPages.kt): without language in English
    expect(sitemap).toContain("<loc>https://errance.litote.org/v/journey?from=London+Kings+Cross&amp;to=Edinburgh</loc>");
    expect(sitemap).toContain("<loc>https://errance.litote.org/v/journey?from=Paris+Gare+de+Lyon&amp;to=Avignon+TGV&amp;lang=fr</loc>");
    expect(sitemap).toContain("<loc>https://errance.litote.org/v/reach?place=Lyon+Part-Dieu&amp;maxTravelTimeMinutes=30&amp;lang=fr</loc>");
    expect(sitemap).toContain("<loc>https://errance.litote.org/v/departures?stop=%E6%96%B0%E5%AE%BF%E9%A7%85&amp;lang=ja</loc>");
    expect(sitemap).not.toContain("lang=en");
    const urls = [...sitemap.matchAll(/<loc>([^<]*)<\/loc>/g)].map((match) => match[1]);
    const examples = exampleLanguages().flatMap((language) => Object.keys(homeExamples(language)));
    expect(urls).toHaveLength(8 + examples.length);
    expect(new Set(urls).size).toBe(urls.length);
  });

  it("lists the legal pages and the ones of the connector for Claude in the sitemap of an instance with legal pages", () => {
    expect(sitemapXml("https://errance.litote.org")).not.toContain("privacy.html");
    const sitemap = sitemapXml("https://errance.litote.org", true);
    for (const path of ["/apps/claude.html", "/apps/privacy.html", "/apps/terms.html", "/bot/privacy.html", "/bot/terms.html", "/chat/privacy.html", "/privacy.html", "/terms.html"]) {
      expect(sitemap).toContain(`<loc>https://errance.litote.org${path}</loc>`);
    }
  });

  it("describes the site and its free web app in the JSON-LD of the home page", () => {
    const script = homeJsonLd("https://errance.litote.org", "Errance </script>");
    expect(script).toMatch(/^<script type="application\/ld\+json">.*<\/script>$/);
    expect(script.match(/<\/script>/g)).toHaveLength(1);
    const data = JSON.parse(script.replace(/^<script[^>]*>/, "").replace(/<\/script>$/, ""));
    expect(data["@context"]).toBe("https://schema.org");
    const [site, app] = data["@graph"];
    expect(site).toMatchObject({ "@type": "WebSite", url: "https://errance.litote.org/", name: "Errance </script>" });
    expect(app).toMatchObject({
      "@type": "WebApplication",
      url: "https://errance.litote.org/",
      applicationCategory: "TravelApplication",
      isAccessibleForFree: true,
      offers: { "@type": "Offer", price: "0" },
    });
  });
});
