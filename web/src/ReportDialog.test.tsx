// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ReportButton } from "./ReportDialog";

const mocks = vi.hoisted(() => ({ callTool: vi.fn(), connectMcp: vi.fn(), reportImage: vi.fn() }));
vi.mock("./mcp", () => ({ callTool: mocks.callTool, connectMcp: mocks.connectMcp }));
vi.mock("./reportImage", () => ({ reportImage: mocks.reportImage }));

const IMAGE = "data:image/jpeg;base64,/9j/4AAQ";
const png = () => new File(["png"], "screenshot.png", { type: "image/png" });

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

  it("attaches an image chosen or pasted, shown before sending, and removable", async () => {
    mocks.reportImage.mockResolvedValue(IMAGE);
    render(<ReportButton context={() => ""} />);
    open();
    const file = screen.getByLabelText(/Attach a screenshot/) as HTMLInputElement;
    fireEvent.change(file, { target: { files: [png()] } });
    await waitFor(() => expect(screen.getByRole("dialog").querySelector("img")?.getAttribute("src")).toBe(IMAGE));

    fireEvent.click(screen.getByRole("button", { name: "Remove the image" }));
    expect(screen.getByRole("dialog").querySelector("img")).toBeNull();

    fireEvent.paste(screen.getByRole("dialog").querySelector("form")!, { clipboardData: { files: [png()] } });
    await waitFor(() => expect(screen.getByRole("dialog").querySelector("img")).not.toBeNull());
    fireEvent.change(textbox(/What went wrong/), { target: { value: "bug" } });
    fireEvent.click(screen.getByRole("button", { name: "Send" }));

    await waitFor(() => expect(mocks.callTool).toHaveBeenCalled());
    expect(mocks.callTool.mock.calls[0][2].screenshot).toBe(IMAGE);
  });

  it("tells when the file cannot be attached", async () => {
    mocks.reportImage.mockResolvedValue(undefined);
    render(<ReportButton context={() => ""} />);
    open();
    fireEvent.change(screen.getByLabelText(/Attach a screenshot/), { target: { files: [new File(["x"], "notes.txt", { type: "text/plain" })] } });

    expect((await screen.findByRole("alert")).textContent).toBe("This image cannot be attached.");
    expect(screen.getByRole("dialog").querySelector("img")).toBeNull();
  });
});
