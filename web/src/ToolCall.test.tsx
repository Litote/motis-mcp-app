// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ToolCallMessagePartProps } from "@assistant-ui/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({ load: vi.fn(), connectMcp: vi.fn() }));

vi.mock("./mcp", () => ({ connectMcp: mocks.connectMcp }));
// the downloads, without the waits of the new attempts (lazyRetry.test.tsx)
vi.mock("./lazyRetry", async () => {
  const { lazy } = await import("react");
  return { lazyRetry: () => lazy(async () => ({ default: await mocks.load() })) };
});

const { ToolCall } = await import("./ToolCall");

const View = ({ toolCallId }: { toolCallId: string }) => <p>view {toolCallId}</p>;
const failure = new TypeError("Failed to fetch dynamically imported module");

const call = (id: string) =>
  ({
    toolCallId: id,
    toolName: "departures",
    args: {},
    argsText: "{}",
    result: { content: [{ type: "text", text: "12:04" }] },
    status: { type: "complete" },
  }) as unknown as ToolCallMessagePartProps;

beforeEach(() => {
  vi.spyOn(console, "error").mockImplementation(() => {});
  mocks.connectMcp.mockResolvedValue({
    tools: new Map([["departures", { name: "departures", _meta: { ui: { resourceUri: "ui://motis/departures.html" } } }]]),
  });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  mocks.load.mockReset();
});

describe("ToolCall", () => {
  it("shows a message in place of the views that fail, the conversation kept, then the views tried again", async () => {
    mocks.load.mockRejectedValueOnce(failure).mockResolvedValue(View);
    render(
      <>
        <p>conversation</p>
        <ToolCall {...call("c1")} />
        <ToolCall {...call("c2")} />
      </>,
    );
    await waitFor(() => expect(screen.getAllByRole("alert")).toHaveLength(2));
    expect(screen.getAllByRole("alert")[0].textContent).toContain(failure.message);
    expect(screen.getByText("conversation")).toBeTruthy();

    fireEvent.click(screen.getAllByRole("button", { name: "Retry" })[0]);
    expect(await screen.findByText("view c1")).toBeTruthy();
    // the other one is tried again by its own button, with the component already loaded
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByText("view c2")).toBeTruthy();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(mocks.load).toHaveBeenCalledTimes(2);
  });

  it("downloads again for the next call after a failure", async () => {
    // a view whose rendering fails: the same message
    const Broken = () => {
      throw new Error("render failed");
    };
    vi.resetModules();
    const { ToolCall: Fresh } = await import("./ToolCall");
    mocks.load.mockResolvedValueOnce(Broken).mockResolvedValue(View);
    render(<Fresh {...call("c1")} />);
    expect((await screen.findByRole("alert")).textContent).toContain("render failed");
    render(<Fresh {...call("c2")} />);
    expect(await screen.findByText("view c2")).toBeTruthy();
  });
});
