// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { CrashReport } from "./App";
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

  it("offers to report the problem, with the form over the page", () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => {});
    render(
      <CrashBoundary page="chat" report={<CrashReport />}>
        <Broken />
      </CrashBoundary>,
    );
    fireEvent.click(screen.getByRole("button", { name: t("report.button") }));
    const context = screen.getByRole("textbox", { name: t("report.context") }) as HTMLTextAreaElement;
    expect(context.value).toMatch(/^page: .* \(crashed\)$/m);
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
