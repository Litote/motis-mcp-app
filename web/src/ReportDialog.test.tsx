// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ReportButton } from "./ReportDialog";

const mocks = vi.hoisted(() => ({ callTool: vi.fn(), connectMcp: vi.fn() }));
vi.mock("./mcp", () => ({ callTool: mocks.callTool, connectMcp: mocks.connectMcp }));

const open = () => fireEvent.click(screen.getByRole("button", { name: "Report a problem" }));
const textbox = (name: RegExp) => screen.getByRole("textbox", { name });

describe("ReportButton", () => {
  beforeEach(() => {
    mocks.connectMcp.mockResolvedValue("mcp");
    mocks.callTool.mockResolvedValue({ content: [{ type: "text", text: "Report r1 received" }] });
  });
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it("opens the form with the context to check and edit, and closes it", () => {
    render(<ReportButton context={() => "model: m\nlast tool calls:\n- departures {}"} />);
    open();
    expect(screen.getByRole("dialog")).toBeTruthy();
    expect((textbox(/Information sent/) as HTMLTextAreaElement).value).toContain("- departures {}");
    expect((screen.getByRole("button", { name: "Send" }) as HTMLButtonElement).disabled).toBe(true);

    fireEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  it("sends the report with the context as edited, then thanks", async () => {
    render(<ReportButton context={() => "model: m"} />);
    open();
    fireEvent.change(textbox(/What went wrong/), { target: { value: "  No train shown " } });
    fireEvent.change(textbox(/Information sent/), { target: { value: "model: edited" } });
    fireEvent.change(textbox(/e-mail/), { target: { value: "me@example.org" } });
    fireEvent.click(screen.getByRole("button", { name: "Send" }));

    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    expect(mocks.callTool).toHaveBeenCalledWith("mcp", "report_problem", {
      description: "No train shown",
      source: "web",
      context: "model: edited",
      contact: "me@example.org",
      language: "en",
    });
    expect(screen.getByTitle("Report a problem").textContent).toBe("Thank you, your report has been sent.");
  });

  it("keeps the form open with the error when the report is refused", async () => {
    mocks.callTool.mockResolvedValue({ isError: true, content: [{ type: "text", text: "Too many reports" }] });
    render(<ReportButton context={() => ""} />);
    open();
    fireEvent.change(textbox(/What went wrong/), { target: { value: "bug" } });
    fireEvent.click(screen.getByRole("button", { name: "Send" }));

    expect((await screen.findByRole("alert")).textContent).toBe("The report could not be sent: Too many reports");
    expect(screen.getByRole("dialog")).toBeTruthy();
  });
});
