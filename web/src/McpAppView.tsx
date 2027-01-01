/**
 * View of a tool call (MCP App): the `ui://` resource of the tool, rendered in the sandbox (sandbox.ts) and connected to
 * the MCP server through an AppBridge, as in the ext-apps reference host. The view receives the tool arguments and
 * result, and can call the server tools itself (navigation: departures of a clicked stop, next page…).
 */
import { useCallback, useEffect, useRef, useState } from "react";
import {
  AppBridge,
  PostMessageTransport,
  buildAllowAttribute,
  type McpUiSandboxProxyReadyNotification,
} from "@modelcontextprotocol/ext-apps/app-bridge";
import type { CallToolResult } from "@modelcontextprotocol/client";
import { loadConfig } from "./config";
import { locale, t, useLanguage } from "./i18n";
import { connectMcp, toolView, type McpServer, type ViewResource } from "./mcp";
import { setViewContext } from "./viewContext";
import { MAX_DEPTH, ViewHistory } from "./viewHistory";
import { theme, useTheme } from "./theme";

const PROXY_READY: McpUiSandboxProxyReadyNotification["method"] = "ui/notifications/sandbox-proxy-ready";

export interface McpAppViewProps {
  toolCallId: string;
  toolName: string;
  /** Name of the view for the screen readers (the title of its frame), in the language of the page: its tool by default. */
  title?: string;
  /** Text of the loader shown until the view has its result, for the screen readers. */
  loadingLabel?: string;
  args: Record<string, unknown>;
  /** Undefined while the tool runs: the view is loaded meanwhile, and given the result when it comes. */
  result?: CallToolResult;
  /** A message sent by the view on behalf of the user (ui/message). */
  onMessage(text: string): void;
  /** The view is on its own page (/v), which has its share panel: the view hides its share button. */
  page?: boolean;
  /**
   * On its page, the view now shows the result of [tool] called with [args]: changed by the user (another destination, a
   * line opened…), or [initial], the call of the page before the user acts (with what the view resolved: a stop id…).
   */
  onShared?(tool: string, args: Record<string, unknown>, initial: boolean): void;
  /** On its page, the page shows the view only, without its form: the view shows a button to show it again. */
  formHidden?: boolean;
  /** On its page, the view asks the page to show its form again. */
  onShowForm?(): void;
  /**
   * Embedded in another site (an iframe), the page of the view outside the site: fullscreen fills the screen (Fullscreen
   * API) rather than the frame, or opens this page in a new tab when the site does not allow it (no `allowfullscreen`).
   */
  embeddedFullPageUrl?: string;
}

/** Host context key of a view on its own page (PAGE_CONTEXT_KEY of ui/src/shared/app.ts). */
const PAGE_CONTEXT_KEY = "errance/page";

/** Key of the call shown by a view in its `ui/update-model-context` (SHARED_CONTEXT_KEY of ui/src/shared/app.ts). */
const SHARED_CONTEXT_KEY = "errance/shared";

/** Host context key of a page showing the view only (FORM_HIDDEN_CONTEXT_KEY of ui/src/shared/app.ts). */
const FORM_HIDDEN_CONTEXT_KEY = "errance/formHidden";

/** Key of a view asking its page to show its form again (SHOW_FORM_CONTEXT_KEY of ui/src/shared/app.ts). */
const SHOW_FORM_CONTEXT_KEY = "errance/showForm";

/** Host context key of a chat keeping the screens of its views in the history of the browser (HISTORY_CONTEXT_KEY of ui/src/shared/app.ts). */
const HISTORY_CONTEXT_KEY = "errance/history";

/**
 * Number of screens to go back to in a view (BACK_CONTEXT_KEY of ui/src/shared/app.ts): given by the view in its
 * `ui/update-model-context` when it changes, and to the view, in the host context, when the user goes back in the browser.
 */
const BACK_CONTEXT_KEY = "errance/back";

/** The tool call `{ tool, args }` given by a view: it is not trusted (sandbox), checked. */
function sharedCall(value: unknown): { tool: string; args: Record<string, unknown>; initial: boolean } | undefined {
  if (typeof value !== "object" || value === null) return undefined;
  const { tool, args, initial } = value as { tool?: unknown; args?: unknown; initial?: unknown };
  if (typeof tool !== "string" || typeof args !== "object" || args === null || Array.isArray(args)) return undefined;
  return { tool, args: args as Record<string, unknown>, initial: initial === true };
}

/** Loads sandbox.html (CSP of the view as query parameter) and resolves when the sandbox is ready. */
async function loadSandbox(iframe: HTMLIFrameElement, view: ViewResource): Promise<void> {
  const { sandboxUrl } = await loadConfig();
  iframe.setAttribute("sandbox", "allow-scripts allow-same-origin allow-forms");
  const allow = buildAllowAttribute(view.permissions);
  if (allow) iframe.setAttribute("allow", allow);
  const ready = new Promise<void>((resolve) => {
    const listener = ({ source, data }: MessageEvent) => {
      if (source === iframe.contentWindow && data?.method === PROXY_READY) {
        window.removeEventListener("message", listener);
        resolve();
      }
    };
    window.addEventListener("message", listener);
  });
  const url = new URL(sandboxUrl);
  if (view.csp) url.searchParams.set("csp", JSON.stringify(view.csp));
  iframe.src = url.href;
  await ready;
}

/** True for an absolute http(s) URL. */
export function isWebLink(url: string): boolean {
  try {
    const { protocol } = new URL(url);
    return protocol === "https:" || protocol === "http:";
  } catch {
    return false;
  }
}

/** Display mode of a view, driven by the host (Close, Escape) or requested by the view (ui/request-display-mode). */
interface DisplayMode {
  isFullscreen(): boolean;
  /** The view has its result: before, its height is the one of its own loader, not followed. */
  isReady(): boolean;
  set(fullscreen: boolean): void;
}

/** Inline, the view sets its height (onsizechange); fullscreen, it fills the window. */
/** Space under a view on its page (/v): its border and the margin of the page. */
const PAGE_VIEW_BOTTOM = 26;

/** Least height given to a view on its page, in a low window: its header and a map of 420 px. */
const PAGE_VIEW_MIN_HEIGHT = 520;

/**
 * Height of a view on its page: from its top in the page to the bottom of the window, which the views of a map fill (taller
 * when their content needs it, their frame following their size).
 */
function pageHeight(iframe: HTMLIFrameElement): number {
  const top = iframe.getBoundingClientRect().top + window.scrollY;
  return Math.max(PAGE_VIEW_MIN_HEIGHT, Math.round(window.innerHeight - top - PAGE_VIEW_BOTTOM));
}

/** Dimensions given to a view: fullscreen, the ones of its frame; on its page, [pageHeight]; in the chat, a maximum height. */
function containerDimensions(iframe: HTMLIFrameElement, fullscreen: boolean, page: boolean) {
  const width = Math.round(iframe.getBoundingClientRect().width);
  if (fullscreen) return { width, height: Math.round(iframe.getBoundingClientRect().height) };
  if (page) return { width, height: pageHeight(iframe) };
  return { width, maxHeight: 6000 };
}

function createBridge(
  mcp: McpServer,
  iframe: HTMLIFrameElement,
  props: McpAppViewProps,
  display: DisplayMode,
): AppBridge {
  const capabilities = mcp.client.getServerCapabilities();
  const bridge = new AppBridge(
    mcp.client,
    mcp.implementation,
    {
      openLinks: {},
      serverTools: capabilities?.tools,
      serverResources: capabilities?.resources,
      // structured on its page only: the call shown by the view (errance/shared), not a context of a model
      updateModelContext: props.page ? { text: {}, structuredContent: {} } : { text: {} },
    },
    {
      hostContext: {
        theme: theme(),
        locale: locale(),
        platform: "web",
        containerDimensions: props.page ? { height: pageHeight(iframe) } : { maxHeight: 6000 },
        displayMode: "inline",
        availableDisplayModes: ["inline", "fullscreen"],
        ...(props.page ? { [PAGE_CONTEXT_KEY]: true, [FORM_HIDDEN_CONTEXT_KEY]: props.formHidden === true } : { [HISTORY_CONTEXT_KEY]: true }),
      },
    },
  );
  bridge.onmessage = ({ content }) => {
    const text = content
      .map((part) => (part.type === "text" ? part.text : ""))
      .join("\n")
      .trim();
    if (text) props.onMessage(text);
    return Promise.resolve({});
  };
  bridge.onopenlink = ({ url }) => {
    // web links only: the views are not trusted (sandbox), a javascript: URL would run in the origin of the app
    if (!isWebLink(url)) return Promise.resolve({ isError: true });
    window.open(url, "_blank", "noopener,noreferrer");
    return Promise.resolve({});
  };
  // on its page, the page has the address of the train opened: its own entry of the history
  const viewHistory = props.page ? undefined : new ViewHistory((depth) => void bridge.sendHostContextChange({ [BACK_CONTEXT_KEY]: depth }));
  bridge.onupdatemodelcontext = ({ content, structuredContent }) => {
    if (structuredContent && BACK_CONTEXT_KEY in structuredContent) {
      const depth = structuredContent[BACK_CONTEXT_KEY];
      if (Number.isInteger(depth) && (depth as number) >= 0 && (depth as number) <= MAX_DEPTH) viewHistory?.setDepth(depth as number);
      return Promise.resolve({});
    }
    // the call shown by the view on its page: not a context for a model
    if (structuredContent && SHOW_FORM_CONTEXT_KEY in structuredContent) {
      if (props.page) props.onShowForm?.();
      return Promise.resolve({});
    }
    if (structuredContent && SHARED_CONTEXT_KEY in structuredContent) {
      const shared = sharedCall(structuredContent[SHARED_CONTEXT_KEY]);
      if (shared && props.page) props.onShared?.(shared.tool, shared.args, shared.initial);
      return Promise.resolve({});
    }
    const text = (content ?? [])
      .map((part) => (part.type === "text" ? part.text : ""))
      .join("\n")
      .trim();
    setViewContext(props.toolCallId, text || null);
    return Promise.resolve({});
  };
  bridge.onsizechange = ({ height }) => {
    // fullscreen, the frame fills the window: the height of the content applies once back inline
    if (height !== undefined) iframe.dataset.inlineHeight = `${height}px`;
    if (height !== undefined && display.isReady() && !display.isFullscreen()) iframe.style.height = `${height}px`;
  };
  bridge.onrequestdisplaymode = ({ mode }) => {
    display.set(mode === "fullscreen");
    return Promise.resolve({ mode: display.isFullscreen() ? "fullscreen" : "inline" });
  };
  const sendDimensions = () => {
    const dimensions = containerDimensions(iframe, display.isFullscreen(), props.page === true);
    if (dimensions.width > 0) void bridge.sendHostContextChange({ containerDimensions: dimensions });
  };
  const resize = new ResizeObserver(sendDimensions);
  resize.observe(iframe);
  // on its page, the height of the window: a window made higher with the frame keeping its width
  if (props.page) window.addEventListener("resize", sendDimensions);
  const onclose = bridge.onclose;
  bridge.onclose = () => {
    resize.disconnect();
    window.removeEventListener("resize", sendDimensions);
    viewHistory?.close();
    onclose?.();
  };
  return bridge;
}

export function McpAppView(props: Readonly<McpAppViewProps>) {
  const iframeRef = useRef<HTMLIFrameElement>(null);
  const [error, setError] = useState<string | null>(null);
  // the view has its result: until then its frame is blank, long on a slow connection
  const [ready, setReady] = useState(false);
  const readyRef = useRef(false);
  // the view initialized, awaiting its arguments and its result
  const [initialized, setInitialized] = useState<AppBridge | null>(null);
  const [fullscreen, setFullscreen] = useState(false);
  const fullscreenRef = useRef(false);
  const bridgeRef = useRef<AppBridge | undefined>(undefined);
  const closeRef = useRef<HTMLButtonElement>(null);
  const viewRef = useRef<HTMLDivElement>(null);
  // The view is set up once per tool call: the props of a completed call do not change
  const propsRef = useRef(props);
  propsRef.current = props;
  const language = useLanguage();
  const shownTheme = useTheme();

  /** Single path for every display mode change: the view is told the mode, then its new dimensions. */
  const setDisplayMode = useCallback((value: boolean) => {
    if (fullscreenRef.current === value) return;
    const fullPage = propsRef.current.embeddedFullPageUrl;
    if (value && fullPage !== undefined && !document.fullscreenEnabled) {
      // embedded, fullscreen in the frame only fills the frame: the page of the view in a tab rather, the view inline
      window.open(fullPage, "_blank", "noopener,noreferrer");
      return;
    }
    fullscreenRef.current = value;
    setFullscreen(value);
    const iframe = iframeRef.current;
    // fullscreen, the frame fills the window (CSS): the inline height of the content is set back once inline
    if (iframe) iframe.style.height = value ? "" : (iframe.dataset.inlineHeight ?? "");
    void bridgeRef.current?.sendHostContextChange({ displayMode: value ? "fullscreen" : "inline" });
    if (fullPage === undefined) return;
    // embedded, the view fills the screen, not only the frame (the click in the view activates this page too)
    if (value) {
      viewRef.current?.requestFullscreen().catch(() => {
        setDisplayMode(false);
        window.open(fullPage, "_blank", "noopener,noreferrer");
      });
    } else if (document.fullscreenElement) {
      void document.exitFullscreen().catch(() => undefined);
    }
  }, []);

  // embedded, the screen left by the browser (its Escape key): the view back inline
  useEffect(() => {
    if (props.embeddedFullPageUrl === undefined) return;
    const onChange = () => !document.fullscreenElement && setDisplayMode(false);
    document.addEventListener("fullscreenchange", onChange);
    return () => document.removeEventListener("fullscreenchange", onChange);
  }, [props.embeddedFullPageUrl, setDisplayMode]);

  // Fullscreen: Escape closes (when the focus is in the app; in the view, the view asks for inline mode itself), the
  // page behind does not scroll
  useEffect(() => {
    if (!fullscreen) return;
    closeRef.current?.focus();
    const onKey = (event: KeyboardEvent) => event.key === "Escape" && setDisplayMode(false);
    window.addEventListener("keydown", onKey);
    const overflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    return () => {
      window.removeEventListener("keydown", onKey);
      document.body.style.overflow = overflow;
    };
  }, [fullscreen, setDisplayMode]);

  const fail = useCallback((e: unknown) => {
    setError(e instanceof Error ? e.message : String(e));
    // no view, so no button to show the form of its page
    if (propsRef.current.page && propsRef.current.formHidden) propsRef.current.onShowForm?.();
  }, []);

  useEffect(() => {
    const iframe = iframeRef.current;
    if (!iframe) return;
    let bridge: AppBridge | undefined;
    let cancelled = false;
    (async () => {
      const mcp = await connectMcp();
      const view = await toolView(mcp, props.toolName);
      if (!view || cancelled) return;
      await loadSandbox(iframe, view);
      if (cancelled) return;
      bridge = createBridge(mcp, iframe, propsRef.current, {
        isFullscreen: () => fullscreenRef.current,
        isReady: () => readyRef.current,
        set: setDisplayMode,
      });
      bridgeRef.current = bridge;
      const viewInitialized = new Promise<void>((resolve) => (bridge!.oninitialized = () => resolve()));
      await bridge.connect(new PostMessageTransport(iframe.contentWindow!, iframe.contentWindow!));
      await bridge.sendSandboxResourceReady({ html: view.html, csp: view.csp, permissions: view.permissions });
      await viewInitialized;
      if (!cancelled) setInitialized(bridge);
    })().catch((e) => {
      if (!cancelled) fail(e);
    });
    return () => {
      cancelled = true;
      setViewContext(props.toolCallId, null);
      bridgeRef.current = undefined;
      readyRef.current = false;
      setInitialized(null);
      setReady(false);
      void bridge?.close();
    };
  }, [props.toolCallId, props.toolName, setDisplayMode, fail]);

  // the arguments and the result, once: when the view is initialized and the tool has answered, whichever comes last
  const answered = props.result !== undefined;
  useEffect(() => {
    const { args, result } = propsRef.current;
    if (!initialized || !answered || !result) return;
    let cancelled = false;
    (async () => {
      await initialized.sendToolInput({ arguments: args });
      // from now on, the height of the view is the one of its result
      readyRef.current = true;
      const iframe = iframeRef.current;
      if (iframe?.dataset.inlineHeight && !fullscreenRef.current) iframe.style.height = iframe.dataset.inlineHeight;
      await initialized.sendToolResult(result);
      if (!cancelled) setReady(true);
    })().catch((e) => {
      if (!cancelled) fail(e);
    });
    return () => {
      cancelled = true;
    };
  }, [initialized, answered, fail]);

  // the language chosen in the chat, also in the views already shown (no change sent before the bridge is set up)
  useEffect(() => {
    void bridgeRef.current?.sendHostContextChange({ locale: locale() });
  }, [language]);

  // on its page, the form shown or hidden by the page, also in the view already shown (its button to show the form)
  useEffect(() => {
    if (props.page) void bridgeRef.current?.sendHostContextChange({ [FORM_HIDDEN_CONTEXT_KEY]: props.formHidden === true });
  }, [props.page, props.formHidden]);

  // the theme chosen in the chat (or the one of the system, when it changes), also in the views already shown
  useEffect(() => {
    void bridgeRef.current?.sendHostContextChange({ theme: shownTheme });
  }, [shownTheme]);

  if (error) return <div className="view-error">{t("view.unavailable", { error })}</div>;
  return (
    <div ref={viewRef} className={fullscreen ? "view view-fullscreen" : "view"}>
      {fullscreen && (
        <button
          ref={closeRef}
          type="button"
          className="view-close"
          onClick={() => setDisplayMode(false)}
          title={t("view.closeTitle")}
        >
          {t("view.close")}
        </button>
      )}
      <iframe ref={iframeRef} title={props.title ?? props.toolName} className="view-frame" />
      {!ready && <output className="view-loading" aria-label={props.loadingLabel} />}
    </div>
  );
}
