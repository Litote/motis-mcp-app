import { describe, expect, it } from "vitest";
import { exampleLanguages, homeExamples } from "./homeExamples";
import { languages } from "./i18n";

describe("homeExamples", () => {
  it("has examples in every language of the site, a departure board and a journey at least", () => {
    for (const language of languages()) {
      expect(exampleLanguages(), language).toContain(language);
      expect(homeExamples(language).departures, language).toBeDefined();
      expect(homeExamples(language).journey, language).toBeDefined();
    }
  });

  it("falls back to the English examples", () => {
    expect(homeExamples("xx")).toBe(homeExamples("en"));
  });
});
