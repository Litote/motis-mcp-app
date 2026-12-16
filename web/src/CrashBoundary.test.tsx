// @vitest-environment jsdom
import { cleanup, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { CrashBoundary } from "./CrashBoundary";
import { t } from "./i18n";

function Broken(): never {
  throw new Error("render failed");
}

describe("CrashBoundary", () => {
  afterEach(() => cleanup());

  it("shows its children while they render", () => {
    render(
      <CrashBoundary page="chat">
        <p>chat</p>
      </CrashBoundary>,
    );
    expect(screen.getByText("chat")).toBeTruthy();
  });

  it("shows a message and a reload button when the rendering fails, the conversation lost in the chat", () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => {});
    render(
      <CrashBoundary page="chat">
        <Broken />
      </CrashBoundary>,
    );
    expect(screen.getByRole("alert").textContent).toContain(t("crash.chat"));
    expect(screen.getByRole("heading").textContent).toBe(t("crash.title"));
    expect(screen.getByRole("button").textContent).toBe(t("crash.reload"));
    log.mockRestore();
  });

  it("tells a page /v to reload, without conversation", () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => {});
    render(
      <CrashBoundary page="viewer">
        <Broken />
      </CrashBoundary>,
    );
    expect(screen.getByRole("alert").textContent).toContain(t("crash.page"));
    log.mockRestore();
  });
});
