// Fake host of the views (App of @modelcontextprotocol/ext-apps), and loading of a view in the jsdom document.
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { vi } from "vitest";
import { withTrains } from "./trains";

type Handler = (params: Record<string, unknown>) => void;

export class FakeApp {
  static last: FakeApp;
  /** The next view fails to connect to the host. */
  static failNextConnection = false;
  /** Locale of the host of the next view. */
  static nextLocale = "en-GB";
  /** The next view is on its own page (/v of the web app). */
  static nextOnPage = false;
  /** Tool of the host context of the next view, if any. */
  static nextTool: string | undefined;
  ontoolinput?: Handler;
  ontoolresult?: Handler;
  ontoolcancelled?: () => void;
  onhostcontextchanged?: Handler;
  hostContext: Record<string, unknown> | undefined = {
    theme: "dark",
    locale: FakeApp.nextLocale,
    availableDisplayModes: ["inline", "fullscreen"],
    displayMode: "inline",
    styles: { variables: { "--color-text-primary": "#000" }, css: { fonts: "@font-face {}" } },
    safeAreaInsets: { top: 1, right: 2, bottom: 3, left: 4 },
    ...(FakeApp.nextOnPage ? { "errance/page": true } : {}),
    ...(FakeApp.nextTool ? { toolInfo: { tool: { name: FakeApp.nextTool } } } : {}),
  };
  hostCapabilities: Record<string, unknown> | undefined = { serverTools: {}, updateModelContext: { text: {}, structuredContent: {} } };
  connect = vi.fn(async () => undefined);
  callServerTool = vi.fn();
  updateModelContext = vi.fn(async (_params: { content: Array<{ type: string; text: string }>; structuredContent?: Record<string, unknown> }) => ({}));
  requestDisplayMode = vi.fn(async ({ mode }: { mode: string }) => ({ mode }));
  openLink = vi.fn(async (_params: { url: string }) => ({}));

  constructor() {
    FakeApp.last = this;
    FakeApp.nextLocale = "en-GB";
    FakeApp.nextOnPage = false;
    FakeApp.nextTool = undefined;
    if (FakeApp.failNextConnection) {
      FakeApp.failNextConnection = false;
      this.connect.mockRejectedValue(new Error("no host"));
    }
  }

  getHostContext() {
    return this.hostContext;
  }

  getHostCapabilities() {
    return this.hostCapabilities;
  }

  /** The host sends the arguments, then the result of the tool call. */
  async toolResult(args: Record<string, unknown>, structuredContent: unknown): Promise<void> {
    this.ontoolinput?.({ arguments: args });
    // with what the server adds to the results for the views (the trains, the board of a station)
    this.ontoolresult?.({ content: [{ type: "text", text: "summary" }], structuredContent: withTrains(structuredContent) });
    await Promise.resolve();
  }

  /** Answers the next server tool calls of the view with [results]. */
  answer(...results: unknown[]): void {
    for (const structuredContent of results) {
      // the result as given when the view asks it: a test may change it meanwhile
      this.callServerTool.mockImplementationOnce(async () =>
        structuredContent instanceof Error
          ? { content: [{ type: "text", text: structuredContent.message }], isError: true }
          : { content: [], structuredContent: withTrains(structuredContent) },
      );
    }
  }
}

export function fixture<T = Record<string, unknown>>(name: string): T {
  return JSON.parse(readFileSync(resolve("src/test", `${name}.json`), "utf8")) as T;
}

/** Puts the body of the page (src/app.html) in the document, with the public origin of the web app given by the server. */
function loadPage(shareOrigin?: string): void {
  const html = readFileSync(resolve("src", "app.html"), "utf8");
  // the public origin of the web app, given by the server to share the view
  document.head.innerHTML = shareOrigin ? `<script type="application/json" id="motis-share">${JSON.stringify({ origin: shareOrigin })}</script>` : "";
  document.body.innerHTML = html.slice(html.indexOf("<body>") + 6, html.indexOf("</body>"));
  vi.resetModules();
}

/** Loads the page, then runs the script of [view] with the title of the view, as the page does: returns its host. */
export async function loadView(view: string, shareOrigin?: string): Promise<FakeApp> {
  loadPage(shareOrigin);
  document.getElementById("title")!.dataset.i18n = `${view}.title`;
  await import(`../${view}.ts`);
  await Promise.resolve();
  return FakeApp.last;
}

/** Loads the page and runs its script (src/main.ts), which loads the view of the tool shown: returns its host. */
export async function loadApp(): Promise<FakeApp> {
  loadPage();
  await import("../main");
  await Promise.resolve();
  return FakeApp.last;
}

/** Waits for the pending promises (tool calls of the view). */
export const flush = () => new Promise((resolve) => setTimeout(resolve));

export const $ = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector)!;
