import { describe, expect, it } from "vitest";
import { meLinks, robotsTxt, sitemapXml, staticHome } from "../vite.config";

describe("files for the search engines (vite.config.ts)", () => {
  it("puts the top of the home page in the HTML, with the instance title and the author of the source", () => {
    const html = staticHome("Errance & co");
    expect(html).toContain("<h1 class=\"home-title\">");
    expect(html).toContain("<span>Errance &amp; co</span>");
    expect(html).toContain("Public transport worldwide");
    expect(html).toContain("Source code (AGPL, Litote)");
  });

  it("lets everything be crawled, with the sitemap when the public URL is known", () => {
    expect(robotsTxt(undefined)).toBe("User-agent: *\nAllow: /\n");
    expect(robotsTxt("https://errance.litote.org")).toContain("Sitemap: https://errance.litote.org/sitemap.xml");
  });

  it("links the profiles of the instance with rel=me, for their verified link", () => {
    expect(meLinks(undefined)).toEqual([]);
    expect(meLinks("https://mastodon.social/@errance, https://example.social/@a\"b http://insecure.example/@c")).toEqual([
      '<link rel="me" href="https://mastodon.social/@errance" />',
      '<link rel="me" href="https://example.social/@a&quot;b" />',
    ]);
  });

  it("lists the home page in the sitemap", () => {
    expect(sitemapXml("https://errance.litote.org")).toContain("<loc>https://errance.litote.org/</loc>");
  });
});
