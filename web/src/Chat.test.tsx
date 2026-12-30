// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ChatModelAdapter, ChatModelRunResult } from "@assistant-ui/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({
  listModels: vi.fn(),
  getFreeQuota: vi.fn(),
  forgetKey: vi.fn(),
  connectMcp: vi.fn(),
  agentSettings: [] as {
    model(): string;
    fallbackModels(): string[];
    browserFallback?(): { model: string; fallbackModels: string[] } | null;
    onRunEnd?(): void;
  }[],
  run: undefined as ChatModelAdapter["run"] | undefined,
  loadBrowserModel: vi.fn(),
  prepareBrowserModel: vi.fn(),
  browserModelSupported: true,
  browserModelState: { status: "ready" } as { status: string; message?: string },
  startLogin: vi.fn(),
}));

vi.mock("./openrouter", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./openrouter")>()),
  listModels: mocks.listModels,
  getFreeQuota: mocks.getFreeQuota,
  forgetKey: mocks.forgetKey,
  startLogin: mocks.startLogin,
}));
vi.mock("./mcp", () => ({ connectMcp: mocks.connectMcp, modelTools: () => [] }));
// no worker in jsdom: the loading of the model in the browser observed
vi.mock("./browserModel", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./browserModel")>()),
  loadBrowserModel: mocks.loadBrowserModel,
  prepareBrowserModel: mocks.prepareBrowserModel,
  // WebGPU (shader-f16) or not, as the test says
  useBrowserModelSupport: () => (mocks.browserModelSupported ? "supported" : "unsuitable-gpu"),
  useBrowserModelState: () => mocks.browserModelState,
}));
// the evaluation ranks Nemotron first, then Nemotron Ultra
vi.mock("./model-scores.json", () => ({
  default: {
    "nvidia/nemotron-3-ultra-550b-a55b:free": { a: { ok: true, seconds: 20, date: "2026-11-24" } },
    "nvidia/nemotron-3.5-super-vl:free": { a: { ok: true, seconds: 5, date: "2026-11-24" } },
  },
}));
vi.mock("./McpAppView", () => ({
  McpAppView: ({ toolName, onMessage }: { toolName: string; onMessage(text: string): void }) => (
    <button type="button" onClick={() => onMessage("More departures")}>
      view of {toolName}
    </button>
  ),
}));
vi.mock("./agent", () => ({
  systemPrompt: (instructions: string) => `${instructions} Be brief.`,
  createAgent: (settings: (typeof mocks.agentSettings)[number]): ChatModelAdapter => {
    mocks.agentSettings.push(settings);
    return {
      run: (options) => mocks.run?.(options) ?? defaultRun(),
    };
    async function* defaultRun(): AsyncGenerator<ChatModelRunResult> {
      yield {
        content: [
          { type: "text", text: "**Next** trains:" },
          {
            type: "tool-call",
            toolCallId: "c1",
            toolName: "departures",
            args: { stop: "Lyon" },
            argsText: '{"stop":"Lyon"}',
            result: { content: [{ type: "text", text: "12:04" }] },
          },
          {
            type: "tool-call",
            toolCallId: "c2",
            toolName: "trip_details",
            args: {},
            argsText: "",
            result: { content: [{ type: "text", text: "unknown trip" }], isError: true },
            isError: true,
          },
        ],
        status: { type: "complete", reason: "stop" },
      } as ChatModelRunResult;
      settings.onRunEnd?.();
    }
  },
}));

const { default: Chat } = await import("./Chat");
const RECOMMENDED = "nvidia/nemotron-3.5-super-vl:free";
const { BROWSER_MODEL, chooseBrowserOnly, isBrowserOnly } = await import("./browserModel");
const { getSelectedModel, setSelectedModel } = await import("./openrouter");
const { chooseLanguage } = await import("./i18n");

const MODELS = [
  { id: "nvidia/nemotron-3.5-super-vl:free", name: "Nemotron", free: true, created: 1 },
  { id: "nvidia/nemotron-3-ultra-550b-a55b:free", name: "Nemotron Ultra", free: true, created: 1 },
  { id: "meta/llama:free", name: "Llama", free: true, created: 1 },
  { id: "openrouter/free", name: "Router", free: true, created: 1 },
  { id: "openai/gpt-5", name: "GPT-5", free: false, created: 2_000_000_000 },
  { id: "openai/gpt-5-codex", name: "GPT-5 Codex", free: false, created: 2_000_000_000 },
];

beforeEach(() => {
  mocks.listModels.mockResolvedValue(MODELS);
  mocks.getFreeQuota.mockResolvedValue({ used: 3, limit: 50, remaining: 47 });
  mocks.connectMcp.mockResolvedValue({
    tools: new Map([
      ["departures", { name: "departures", _meta: { ui: { resourceUri: "ui://motis/departures.html" } } }],
      ["trip_details", { name: "trip_details" }],
    ]),
  });
  vi.stubGlobal(
    "ResizeObserver",
    vi.fn(function () {
      return { observe: vi.fn(), unobserve: vi.fn(), disconnect: vi.fn() };
    }),
  );
  Element.prototype.scrollTo = vi.fn();
  localStorage.clear();
});

afterEach(async () => {
  cleanup();
  await chooseLanguage(undefined);
  vi.clearAllMocks();
  vi.unstubAllGlobals();
  mocks.agentSettings.length = 0;
  mocks.run = undefined;
  mocks.browserModelSupported = true;
  mocks.browserModelState = { status: "ready" };
});

describe("Chat", () => {
  it("without an OpenRouter account: the model in the browser only, loaded and prepared", async () => {
    mocks.connectMcp.mockResolvedValue({ instructions: "MOTIS server.", tools: new Map(), resources: new Map() });
    render(<Chat apiKey={null} />);

    const picker = screen.getByLabelText("Model") as HTMLSelectElement;
    expect([...picker.options].map((o) => o.textContent)).toEqual(["MOTIS explorer: LFM2.5 350M (local, Dec 30, 260 MB)"]);
    expect(mocks.loadBrowserModel).toHaveBeenCalled();
    // no request to OpenRouter without an account
    expect(mocks.listModels).not.toHaveBeenCalled();
    expect(mocks.getFreeQuota).not.toHaveBeenCalled();
    await waitFor(() => expect(mocks.prepareBrowserModel).toHaveBeenCalledWith(expect.stringContaining("MOTIS server."), []));
    expect(screen.queryByText(/free requests left/)).toBeNull();
    expect(mocks.getFreeQuota).not.toHaveBeenCalled();
  });

  it("without an OpenRouter account: goes back to the home page, the choice of the model in the browser forgotten", () => {
    chooseBrowserOnly();
    setSelectedModel(BROWSER_MODEL);
    render(<Chat apiKey={null} />);
    expect(screen.queryByText("Log out")).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: "Back to the home page" }));

    expect(isBrowserOnly()).toBe(false);
    expect(getSelectedModel()).toBeNull();
  });

  it("offers the model in the browser only where the browser runs it", async () => {
    mocks.browserModelSupported = false;
    render(<Chat apiKey="sk-or-v1-key" />);
    const picker = screen.getByLabelText("Model") as HTMLSelectElement;
    await waitFor(() => expect(picker.options.length).toBe(5));
    expect([...picker.options].some((o) => o.value === BROWSER_MODEL)).toBe(false);
  });

  it("with an OpenRouter key: OpenRouter as the fallback of the model in the browser, if the user wants it", async () => {
    localStorage.setItem("openrouter-model", BROWSER_MODEL);
    render(<Chat apiKey="sk-or-v1-key" />);
    const option = screen.getByLabelText(/OpenRouter if it fails/) as HTMLInputElement;
    await waitFor(() => expect(mocks.agentSettings[0].browserFallback?.()).toBeNull());
    expect(option.checked).toBe(false);

    fireEvent.click(option);
    expect(option.checked).toBe(true);
    expect(localStorage.getItem("motis.browserFallback")).toBe("1");
    await waitFor(() =>
      expect(mocks.agentSettings[0].browserFallback?.()).toEqual({
        model: RECOMMENDED,
        fallbackModels: ["nvidia/nemotron-3-ultra-550b-a55b:free"],
      }),
    );
  });

  it("without an OpenRouter account: OpenRouter added as a backup by logging in, the model in the browser kept", async () => {
    mocks.connectMcp.mockResolvedValue({ instructions: "MOTIS server.", tools: new Map(), resources: new Map() });
    mocks.startLogin.mockResolvedValue(undefined);
    render(<Chat apiKey={null} />);
    fireEvent.click(screen.getByRole("button", { name: "Add OpenRouter as a backup" }));
    expect(localStorage.getItem("motis.browserFallback")).toBe("1");
    expect(mocks.startLogin).toHaveBeenCalled();
  });

  it("without an OpenRouter account: shows the login that failed, on the way back or before leaving", async () => {
    mocks.connectMcp.mockResolvedValue({ instructions: "MOTIS server.", tools: new Map(), resources: new Map() });
    mocks.startLogin.mockRejectedValue(new Error("no crypto"));
    render(<Chat apiKey={null} loginError="Login expired: please try again." />);
    expect(screen.getByRole("alert").textContent).toBe("Login expired: please try again.");
    fireEvent.click(screen.getByRole("button", { name: "Add OpenRouter as a backup" }));
    expect(await screen.findByText("no crypto")).toBeDefined();
  });

  describe("the GPU failing to run the model in the browser", () => {
    const lost = { status: "error", message: "GPU device lost: VK_ERROR_DEVICE_LOST" };
    const offer = { name: "Continue with OpenRouter" };
    beforeEach(() => {
      mocks.connectMcp.mockResolvedValue({ instructions: "MOTIS server.", tools: new Map(), resources: new Map() });
      localStorage.setItem("openrouter-model", BROWSER_MODEL);
      mocks.browserModelState = lost;
    });

    it("with an OpenRouter key: explained, then the question asked again to OpenRouter once the user agrees", async () => {
      const askedTo: string[] = [];
      mocks.run = async function* () {
        const model = mocks.agentSettings[0].model();
        askedTo.push(model);
        if (model === BROWSER_MODEL) throw new Error(lost.message);
        yield { content: [{ type: "text", text: "At 12:04." }], status: { type: "complete", reason: "stop" } } as ChatModelRunResult;
      };
      render(<Chat apiKey="sk-or-v1-key" />);
      await waitFor(() => expect((screen.getByLabelText("Model") as HTMLSelectElement).options.length).toBe(6));
      fireEvent.change(screen.getByPlaceholderText(/./), { target: { value: "Next trains at Lyon?" } });
      fireEvent.click(screen.getByRole("button", { name: "Send" }));
      await waitFor(() => expect(askedTo).toEqual([BROWSER_MODEL]));
      expect(screen.getByText(/could not run the local model.*will be sent to it/)).toBeDefined();
      await waitFor(() => expect(screen.getByRole("button", { name: "Send" })).toBeDefined());
      fireEvent.click(screen.getByRole("button", offer));
      expect(await screen.findByText("At 12:04.")).toBeDefined();
      expect(askedTo).toEqual([BROWSER_MODEL, RECOMMENDED]);
      expect(getSelectedModel()).toBeNull();
      expect(screen.queryByRole("button", offer)).toBeNull();
    });

    it("without an account: the login, then a model of OpenRouter", () => {
      mocks.startLogin.mockResolvedValue(undefined);
      render(<Chat apiKey={null} />);
      expect(screen.getByText(/ask your question again/)).toBeDefined();
      fireEvent.click(screen.getByRole("button", offer));
      expect(mocks.startLogin).toHaveBeenCalled();
      expect(getSelectedModel()).toBeNull();
    });

    it("with OpenRouter as the backup already chosen: explained only", () => {
      localStorage.setItem("motis.browserFallback", "1");
      render(<Chat apiKey="sk-or-v1-key" />);
      expect(screen.getByText(/As you chose, OpenRouter answers instead/)).toBeDefined();
      expect(screen.queryByRole("button", offer)).toBeNull();
    });

    it("on a device that cannot run it, chosen before: nothing downloaded, nothing to retry", () => {
      mocks.browserModelSupported = false;
      mocks.browserModelState = { status: "idle" };
      render(<Chat apiKey={null} />);
      expect(screen.getByRole("button", offer)).toBeDefined();
      expect(screen.queryByRole("button", { name: "Retry" })).toBeNull();
      expect(mocks.loadBrowserModel).not.toHaveBeenCalled();
    });

    it("not for another failure of the model", () => {
      mocks.browserModelState = { status: "error", message: "tokenizer.json: HTTP 503" };
      render(<Chat apiKey={null} />);
      expect(screen.queryByRole("button", offer)).toBeNull();
      expect(screen.getByRole("alert").textContent).toContain("HTTP 503");
    });
  });

  it("folds the settings of the header under a button, again once a question is sent", async () => {
    render(<Chat apiKey="sk-or-v1-key" />);
    const menu = screen.getByRole("button", { name: "Options" });
    expect(menu.getAttribute("aria-expanded")).toBe("false");
    fireEvent.click(menu);
    expect(menu.getAttribute("aria-expanded")).toBe("true");
    fireEvent.change(screen.getByPlaceholderText(/./), { target: { value: "Next trains at Lyon?" } });
    fireEvent.click(screen.getByRole("button", { name: "Send" }));
    await waitFor(() => expect(menu.getAttribute("aria-expanded")).toBe("false"));
  });

  it("closes the keyboard of a touch screen when a question is sent, and does not open it by itself", async () => {
    vi.stubGlobal("matchMedia", (query: string) => ({ matches: query === "(pointer: coarse)", addEventListener: vi.fn(), removeEventListener: vi.fn() }));
    let finish = () => {};
    mocks.run = async function* () {
      await new Promise<void>((resolve) => (finish = resolve));
      yield { content: [{ type: "text", text: "At 12:04." }], status: { type: "complete", reason: "stop" } } as ChatModelRunResult;
    };
    render(<Chat apiKey="sk-or-v1-key" />);
    const input = screen.getByPlaceholderText(/./);
    expect(document.activeElement).not.toBe(input);
    input.focus();
    fireEvent.click(document.querySelector(".suggestion")!);
    await waitFor(() => expect(document.activeElement).not.toBe(input));
    finish();
    expect(await screen.findByText("At 12:04.")).toBeDefined();
    expect(document.activeElement).not.toBe(input);
  });

  it("shows the models, the free quota and the suggestions", async () => {
    render(<Chat apiKey="sk-or-v1-key" />);

    expect(await screen.findByText("47/50 free requests left")).toBeDefined();
    const picker = screen.getByLabelText("Model") as HTMLSelectElement;
    await waitFor(() => expect(picker.options.length).toBe(6));
    expect([...picker.options].map((o) => o.textContent)).toEqual([
      "MOTIS explorer: LFM2.5 350M (local, Dec 30, 260 MB)",
      "Nemotron (recommended)",
      "Nemotron Ultra",
      "Llama",
      "Router",
      "GPT-5",
    ]);
    expect(screen.getByText("Next departures at Lyon Part-Dieu")).toBeDefined();
    // the conversation in the main landmark, the header out of it
    expect(screen.getByRole("main").textContent).toContain("Next departures at Lyon Part-Dieu");
    expect(screen.getByRole("main").textContent).not.toContain("free requests left");
    // free models fall back on the free models reliable with the tools
    expect(mocks.agentSettings[0].fallbackModels()).toEqual(["nvidia/nemotron-3-ultra-550b-a55b:free"]);
  });

  it("links the privacy policy of the chat, on an instance with legal pages only", () => {
    const { rerender } = render(<Chat apiKey="sk-or-v1-key" />);
    expect(screen.queryByRole("link", { name: "Privacy" })).toBeNull();
    rerender(<Chat apiKey="sk-or-v1-key" legalPages />);
    expect(screen.getByRole("link", { name: "Privacy" }).getAttribute("href")).toBe("/chat/privacy.html#en");
  });

  it("names the instance in its header", async () => {
    render(<Chat apiKey="sk-or-v1-key" title="Errance" />);

    expect(await screen.findByRole("heading", { level: 1, name: "Errance" })).toBeDefined();
    expect(screen.queryByText("MOTIS explorer")).toBeNull();
  });

  it("selects a model, all models included", async () => {
    render(<Chat apiKey="sk-or-v1-key" />);
    const picker = screen.getByLabelText("Model") as HTMLSelectElement;
    await waitFor(() => expect(picker.options.length).toBe(6));

    fireEvent.click(screen.getByLabelText(/All models/));
    expect(picker.options.length).toBe(7);
    fireEvent.change(picker, { target: { value: "openai/gpt-5" } });

    expect(localStorage.getItem("openrouter-model")).toBe("openai/gpt-5");
    expect(mocks.agentSettings[0].model()).toBe("openai/gpt-5");
    expect(mocks.agentSettings[0].fallbackModels()).toEqual([]);
    // another free model falls back on the default one first
    fireEvent.change(picker, { target: { value: "meta/llama:free" } });
    expect(mocks.agentSettings[0].fallbackModels()).toEqual([
      "nvidia/nemotron-3.5-super-vl:free",
      "nvidia/nemotron-3-ultra-550b-a55b:free",
    ]);
  });

  it("recommends and selects the best model of the evaluation still free", async () => {
    mocks.listModels.mockResolvedValue(MODELS.filter((m) => m.id !== RECOMMENDED));
    render(<Chat apiKey="sk-or-v1-key" />);
    const picker = screen.getByLabelText("Model") as HTMLSelectElement;

    await waitFor(() => expect(picker.value).toBe("nvidia/nemotron-3-ultra-550b-a55b:free"));
    expect(picker.options[picker.selectedIndex].textContent).toBe("Nemotron Ultra (recommended)");
    expect(mocks.agentSettings[0].model()).toBe("nvidia/nemotron-3-ultra-550b-a55b:free");
    expect(mocks.agentSettings[0].fallbackModels()).toEqual([]);
    // not chosen by the user: still follows the evaluation
    expect(localStorage.getItem("openrouter-model")).toBeNull();
  });

  it("forgets the choice when the recommended model is selected again", async () => {
    localStorage.setItem("openrouter-model", "meta/llama:free");
    render(<Chat apiKey="sk-or-v1-key" />);
    const picker = screen.getByLabelText("Model") as HTMLSelectElement;
    await waitFor(() => expect(picker.options.length).toBe(6));
    expect(picker.value).toBe("meta/llama:free");

    fireEvent.change(picker, { target: { value: RECOMMENDED } });

    expect(picker.value).toBe(RECOMMENDED);
    expect(mocks.agentSettings[0].model()).toBe(RECOMMENDED);
    expect(localStorage.getItem("openrouter-model")).toBeNull();
  });

  it("keeps a selected model missing from the list", async () => {
    localStorage.setItem("openrouter-model", "gone/model");
    render(<Chat apiKey="sk-or-v1-key" />);
    const picker = screen.getByLabelText("Model") as HTMLSelectElement;

    await waitFor(() => expect(picker.options.length).toBe(7));
    expect(picker.options[0].textContent).toBe("gone/model");
  });

  it("runs the agent: answer, tool calls with their view, errors", async () => {
    render(<Chat apiKey="sk-or-v1-key" />);

    fireEvent.click(screen.getByText("Next departures at Lyon Part-Dieu"));

    expect(await screen.findByText("Next")).toBeDefined();
    expect(screen.getByText("departures")).toBeDefined();
    expect(screen.getByText('{"stop":"Lyon"}')).toBeDefined();
    // a tool error stays in the collapsed details instead of being shown in red
    expect(document.querySelector(".tool-error")).toBeNull();
    expect(document.body.textContent).toContain("unknown trip");
    // the view sends a message to the thread
    fireEvent.click(await screen.findByText("view of departures"));
    expect(await screen.findByText("More departures")).toBeDefined();
    // the quota is refreshed after each run
    await waitFor(() => expect(mocks.getFreeQuota.mock.calls.length).toBeGreaterThanOrEqual(2));
  });

  it("shows a loader while waiting for the model", async () => {
    let answer!: () => void;
    const answered = new Promise<void>((resolve) => (answer = resolve));
    mocks.run = async function* () {
      await answered;
      yield { content: [{ type: "text", text: "Done" }], status: { type: "complete", reason: "stop" } } as ChatModelRunResult;
    };
    render(<Chat apiKey="sk-or-v1-key" />);

    fireEvent.click(screen.getByText("Next departures at Lyon Part-Dieu"));

    expect(await screen.findByRole("status", { name: "Thinking…" })).toBeDefined();
    answer();
    expect(await screen.findByText("Done")).toBeDefined();
    expect(screen.queryByRole("status", { name: "Thinking…" })).toBeNull();
  });

  it("shows the models that answered", async () => {
    mocks.run = async function* () {
      yield {
        content: [{ type: "text", text: "Done" }],
        status: { type: "complete", reason: "stop" },
        metadata: { custom: { models: ["a/first:free", "b/fallback:free"] } },
      } as ChatModelRunResult;
    };
    render(<Chat apiKey="sk-or-v1-key" />);

    fireEvent.click(screen.getByText("Next departures at Lyon Part-Dieu"));

    expect(await screen.findByText("a/first:free → b/fallback:free")).toBeDefined();
  });

  it("reports a problem with an answer once it ended: its own tool calls and the models that answered", async () => {
    let end!: () => void;
    const ended = new Promise<void>((resolve) => (end = resolve));
    const answer = (stop: string, model: string) => ({
      content: [
        { type: "text", text: `Trains of ${stop}` },
        { type: "tool-call", toolCallId: stop, toolName: "trip_details", args: { stop }, argsText: "", result: { content: [] } },
      ],
      status: { type: "complete", reason: "stop" },
      metadata: { custom: { models: [model] } },
    });
    let runs = 0;
    mocks.run = async function* () {
      if (runs++ === 0) yield answer("Lyon", "a/first:free") as unknown as ChatModelRunResult;
      else {
        yield { content: [{ type: "text", text: "Wait" }] } as ChatModelRunResult;
        await ended;
        yield answer("Paris", "b/second:free") as unknown as ChatModelRunResult;
      }
    };
    render(<Chat apiKey="sk-or-v1-key" />);
    const reports = () => document.querySelectorAll<HTMLButtonElement>(".message-report button");

    fireEvent.click(screen.getByText("Next departures at Lyon Part-Dieu"));
    await screen.findByText("Trains of Lyon");
    await waitFor(() => expect(reports()).toHaveLength(1));
    fireEvent.change(screen.getByPlaceholderText(/./), { target: { value: "And Paris?" } });
    fireEvent.click(await screen.findByRole("button", { name: "Send" }));
    await screen.findByText("Wait");
    // not under the answer still running
    expect(reports()).toHaveLength(1);
    end();
    await waitFor(() => expect(reports()).toHaveLength(2));

    fireEvent.click(reports()[0]);
    const context = (screen.getByRole("textbox", { name: /Information sent/ }) as HTMLTextAreaElement).value;
    expect(context).toContain("model: a/first:free");
    expect(context).toContain('- trip_details {"stop":"Lyon"}');
    expect(context).not.toContain("Paris");
    expect(context).not.toContain("Trains of");
  });

  it("exports the conversation in Markdown, to the clipboard or else as a file", async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", { value: { writeText }, configurable: true });
    render(<Chat apiKey="sk-or-v1-key" />);
    const button = screen.getByText("Export") as HTMLButtonElement;
    expect(button.disabled).toBe(true);

    fireEvent.click(screen.getByText("Next departures at Lyon Part-Dieu"));
    expect(await screen.findByText("Next")).toBeDefined();
    fireEvent.click(button);

    expect(await screen.findByText("Copied ✓")).toBeDefined();
    const markdown = writeText.mock.calls[0][0] as string;
    expect(markdown).toContain(`- Model: \`${RECOMMENDED}\``);
    expect(markdown).toContain("### User\n\nNext departures at Lyon Part-Dieu");
    expect(markdown).toContain("<details><summary>Tool <code>trip_details</code> (error)</summary>");

    // clipboard refused: downloaded
    writeText.mockRejectedValue(new Error("denied"));
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    URL.createObjectURL = vi.fn(() => "blob:conversation");
    URL.revokeObjectURL = vi.fn();
    await waitFor(() => expect(screen.getByText("Export")).toBeDefined(), { timeout: 3000 });
    fireEvent.click(screen.getByText("Export"));
    expect(await screen.findByText("Downloaded ✓")).toBeDefined();
    expect(click).toHaveBeenCalled();
    click.mockRestore();
  });

  it("changes the language of the texts, the conversation kept", async () => {
    render(<Chat apiKey="sk-or-v1-key" />);
    fireEvent.click(screen.getByText("Next departures at Lyon Part-Dieu"));
    expect(await screen.findByText("Next")).toBeDefined();
    await waitFor(() => expect(screen.getByText("Send")).toBeDefined());

    const picker = screen.getByLabelText("Language") as HTMLSelectElement;
    expect(picker.value).toBe("");
    expect([...picker.options].find((o) => o.value === "de")?.textContent).toBe("Deutsch");
    fireEvent.change(picker, { target: { value: "fr" } });

    expect(await screen.findByText("Envoyer")).toBeDefined();
    expect(screen.getByText("Se déconnecter")).toBeDefined();
    expect(screen.getByText("Next")).toBeDefined();
    expect(localStorage.getItem("language")).toBe("fr");
  });

  it("logs out", async () => {
    mocks.getFreeQuota.mockRejectedValue(new Error("offline"));
    mocks.listModels.mockRejectedValue(new Error("offline"));
    render(<Chat apiKey="sk-or-v1-key" />);

    fireEvent.click(screen.getByText("Log out"));

    expect(mocks.forgetKey).toHaveBeenCalled();
    expect(screen.queryByText(/free requests left/)).toBeNull();
  });
});
