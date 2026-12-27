// @vitest-environment jsdom
import { afterEach, describe, expect, it } from "vitest";
import { act, cleanup, render } from "@testing-library/react";
import { createElement } from "react";
import { chooseTheme, chosenTheme, nextTheme, theme } from "./theme";
import { ThemeButton } from "./ThemeButton";

describe("theme", () => {
  afterEach(() => chooseTheme(undefined));

  it("cycles system, light, dark", () => {
    expect(nextTheme(undefined)).toBe("light");
    expect(nextTheme("light")).toBe("dark");
    expect(nextTheme("dark")).toBeUndefined();
  });

  it("names the theme chosen on its button, also when the theme shown does not change", () => {
    // the system of the test is light
    const { container } = render(createElement(ThemeButton));
    const button = container.querySelector("button")!;
    expect(button.title).toContain("system");
    act(() => button.click());
    expect(button.title).toContain("light");
    cleanup();
  });

  it("applies and remembers the chosen theme", () => {
    chooseTheme("dark");
    expect(theme()).toBe("dark");
    expect(chosenTheme()).toBe("dark");
    expect(document.documentElement.dataset.theme).toBe("dark");
    expect(localStorage.getItem("theme")).toBe("dark");
  });

  it("follows the system when no theme is chosen", () => {
    chooseTheme("light");
    chooseTheme(undefined);
    expect(document.documentElement.dataset.theme).toBeUndefined();
    expect(localStorage.getItem("theme")).toBeNull();
  });
});
