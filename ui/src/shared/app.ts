// Connection of a view to its host (MCP Apps), theming, and server tool calls.
import {
  App,
  applyDocumentTheme,
  applyHostFonts,
  applyHostStyleVariables,
  type McpUiDisplayMode,
  type McpUiHostContext,
} from "@modelcontextprotocol/ext-apps";
import { hostLocale, language, type MessageKey, setLocale, t, translateDocument } from "./i18n";
import { enableErrorReports, trackErrors } from "./errors";
import { enableReport, hostName, installReport } from "./report";
import { shareLink, shareOrigin } from "./share";
import "./style.css";

export type Args = Record<string, unknown>;

interface ToolResultLike {
  content?: Array<{ type: string; text?: string }>;
  structuredContent?: Record<string, unknown>;
  isError?: boolean;
  _meta?: Record<string, unknown>;
}

type Legs = { legs?: Array<Record<string, unknown>> };

/**
 * Paths of the legs of a result, in its `_meta` (see core/.../dto/Dtos.kt LegPolylines): not in the structured
 * content, which some hosts give to the model. Same shape as the result: by itinerary then leg, or by leg for `itinerary`.
 */
interface LegPolylines {
  itineraries?: unknown[][];
  direct?: unknown[][];
  itinerary?: unknown[];
}

function putPolylines(itinerary: Legs | undefined, polylines: unknown[] | undefined): Legs | undefined {
  if (!itinerary?.legs || !polylines) return itinerary;
  return { ...itinerary, legs: itinerary.legs.map((leg, i) => (polylines[i] ? { ...leg, polyline: polylines[i] } : leg)) };
}

/**
 * [value] with the [patch] of `_meta.viewPatch` put back (see core/.../ToolSupport.kt ToolOutput.split): the same
 * shape, with only the fields for the view (the trains, the board), null in an array for an element without them.
 */
export function mergePatch(value: unknown, patch: unknown): unknown {
  if (patch == null) return value;
  if (Array.isArray(value) && Array.isArray(patch)) return value.map((item, i) => mergePatch(item, patch[i]));
  if (value && patch && typeof value === "object" && typeof patch === "object" && !Array.isArray(value) && !Array.isArray(patch)) {
    const merged: Record<string, unknown> = { ...(value as Record<string, unknown>) };
    for (const [key, item] of Object.entries(patch)) merged[key] = mergePatch(merged[key], item);
    return merged;
  }
  return patch;
}

/**
 * Structured content of [result] with the data for the view only put back from its `_meta` (see core/.../ToolSupport.kt
 * ToolOutput): the top-level fields of `_meta.view` (e.g. the stops with their coordinates, in place of those without
 * given to the model), the fields of `_meta.viewPatch` at any depth (the trains, the board), and the paths of the legs.
 */
export function structuredData(result: ToolResultLike): Record<string, unknown> | undefined {
  const content = result.structuredContent;
  const view = result._meta?.view as Record<string, unknown> | undefined;
  const withView = content && view ? { ...content, ...view } : content;
  const data = withView && mergePatch(withView, result._meta?.viewPatch) as Record<string, unknown>;
  const polylines = result._meta?.legPolylines as LegPolylines | undefined;
  if (!data || !polylines) return data;
  const merged: Record<string, unknown> = { ...data };
  for (const key of ["itineraries", "direct"] as const) {
    const itineraries = data[key] as Legs[] | undefined;
    if (itineraries && polylines[key]) merged[key] = itineraries.map((it, i) => putPolylines(it, polylines[key]?.[i]));
  }
  if (polylines.itinerary) merged.itinerary = putPolylines(data.itinerary as Legs | undefined, polylines.itinerary);
  return merged;
}

export interface ViewHandlers {
  /** Data of a tool result (structuredContent), and the arguments of the call when known. */
  render(data: { kind: string } & Record<string, unknown>, args: Args): void;
  /** Called when the host changes the theme. */
  themeChanged?(theme: "light" | "dark"): void;
  /** Called when the view goes fullscreen or back inline (the document has `data-display-mode` set already). */
  displayModeChanged?(mode: McpUiDisplayMode): void;
  /**
   * The view fills the height given by its page (/v) when inline, its map taking what its other panels leave (style.css,
   * `data-fill-page`): the views of a map. The other views keep the height of their content.
   */
  fillsPage?: boolean;
  /**
   * Loads again what the view shows, for the current time (refresh button of the header, shown once a result is rendered
   * when given). The errors are reported in the status bar by the tool calls.
   */
  refresh?(): Promise<void>;
  /** The user went back in the browser: the view goes back until it has [depth] screens to go back to (see [setBackDepth]). */
  goBack?(depth: number): void;
}

/** True when the view is fullscreen: the views lay their content out to fill the window (style.css). */
export const isFullscreen = (): boolean => document.documentElement.dataset.displayMode === "fullscreen";

/** Sets the display mode of the document, and tells the view when it changes. */
function setDisplayMode(mode: McpUiDisplayMode, handlers: ViewHandlers): void {
  if (document.documentElement.dataset.displayMode === mode) return;
  document.documentElement.dataset.displayMode = mode;
  handlers.displayModeChanged?.(mode);
}

export { hostLocale } from "./i18n";

const refreshButton = () => document.getElementById("refresh") as HTMLButtonElement | null;

/** Shows the refresh button of the header, or hides it (e.g. a view showing something that does not change with time). */
export function showRefresh(visible: boolean): void {
  const button = refreshButton();
  if (button) button.hidden = !visible;
}

const statusEl = () => document.getElementById("status");

export function setStatus(text: string, kind: "info" | "warning" | "error" | "loading" = "info"): void {
  const el = statusEl();
  if (!el) return;
  el.textContent = text;
  el.dataset.kind = kind;
  // an error interrupts the screen reader, the rest waits
  el.setAttribute("role", kind === "error" ? "alert" : "status");
  el.hidden = text === "";
}

/** Status of a failed tool result: the reason given by the server, else its text. */
function failureText(result: ToolResultLike): string {
  return failureReason(result._meta) ?? knownError(textOf(result)) ?? t("requestFailed", { error: textOf(result) || t("error") });
}

function textOf(result: ToolResultLike): string {
  return (result.content ?? [])
    .filter((c) => c.type === "text")
    .map((c) => c.text ?? "")
    .join("\n");
}

/** Theme, styles, language and margins of the host, also applied by the page before its view is loaded. */
function applyPageContext(ctx: McpUiHostContext): void {
  if (ctx.theme) applyDocumentTheme(ctx.theme);
  if (ctx.styles?.variables) applyHostStyleVariables(ctx.styles.variables);
  if (ctx.styles?.css?.fonts) applyHostFonts(ctx.styles.css.fonts);
  if (ctx.locale) {
    setLocale(ctx.locale);
    if (statusEl()?.dataset.kind === "loading") setStatus(t("loading"), "loading");
  }
  if (ctx.safeAreaInsets) {
    const { top, right, bottom, left } = ctx.safeAreaInsets;
    document.body.style.padding = `${top}px ${right}px ${bottom}px ${left}px`;
  }
}

function applyContext(ctx: McpUiHostContext, handlers: ViewHandlers): void {
  applyPageContext(ctx);
  if (ctx.theme) handlers.themeChanged?.(ctx.theme);
  const fullscreen = document.getElementById("fullscreen");
  if (fullscreen && ctx.availableDisplayModes) {
    fullscreen.hidden = !ctx.availableDisplayModes.includes("fullscreen");
  }
  if (ctx.displayMode) setDisplayMode(ctx.displayMode, handlers);
  if (PAGE_CONTEXT_KEY in ctx) onPage = ctx[PAGE_CONTEXT_KEY] === true;
  if (HISTORY_CONTEXT_KEY in ctx) hostHistory = ctx[HISTORY_CONTEXT_KEY] === true;
  const depth = ctx[BACK_CONTEXT_KEY];
  if (typeof depth === "number") {
    hostDepth = depth;
    handlers.goBack?.(depth);
  }
  if (FORM_HIDDEN_CONTEXT_KEY in ctx) formHidden = ctx[FORM_HIDDEN_CONTEXT_KEY] === true;
  if (ctx.containerDimensions) pageHeight = "height" in ctx.containerDimensions ? ctx.containerDimensions.height : undefined;
  updateFillPage(handlers);
  updateFormButton();
  updateShare();
  sendShared();
}

/** Height given by the host to the view (containerDimensions.height): on its page, the one of the window. */
let pageHeight: number | undefined;

/**
 * On its page, a view filling it ([ViewHandlers.fillsPage]) is at least as high as the height given by the page: the
 * view of a map fills the window, its map taking the height left (style.css). Not in the chat, which gives a maximum
 * height only, nor embedded in another site.
 */
function updateFillPage(handlers: ViewHandlers): void {
  const root = document.documentElement;
  if (handlers.fillsPage && onPage && pageHeight) {
    root.dataset.fillPage = "true";
    root.style.setProperty("--page-height", `${pageHeight}px`);
  } else {
    delete root.dataset.fillPage;
    root.style.removeProperty("--page-height");
  }
}

/** Current theme of the document (set by the host, or by the system preference). */
export function currentTheme(): "light" | "dark" {
  const theme = document.documentElement.dataset.theme;
  if (theme === "light" || theme === "dark") return theme;
  return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
}

/** Source of the reports of the view [name]: e.g. `departures` for "MOTIS departures". */
export const reportSource = (name: string): string =>
  name.replace(/^MOTIS\s+/i, "").toLowerCase().replaceAll(/[^a-z0-9]+/g, "-").replaceAll(/^-|-$/g, "");

const shareButton = () => document.getElementById("share") as HTMLButtonElement | null;

/**
 * The host context key telling that the view is on its own page (/v of the web app), which has the share panel: no share
 * button in the view.
 */
export const PAGE_CONTEXT_KEY = "errance/page";

/**
 * Key of the structured content of `ui/update-model-context` giving the tool call of what the view shows (`{ tool, args,
 * initial }`), sent on its page only: the page follows in its URL and its share panel what the user changes. `initial`: the
 * call of the page as the view shows it before the user acts in it (with what it resolved: a stop id, the tab of a station…).
 */
export const SHARED_CONTEXT_KEY = "errance/shared";

/**
 * The host context key telling that the page of the view (/v) shows the view only, without its form: the view shows a
 * button to show the form.
 */
export const FORM_HIDDEN_CONTEXT_KEY = "errance/formHidden";

/** Key of the structured content of `ui/update-model-context` asking the page of the view to show its form again. */
export const SHOW_FORM_CONTEXT_KEY = "errance/showForm";

/** The host context key telling that the chat keeps the screens of the view in the history of the browser. */
export const HISTORY_CONTEXT_KEY = "errance/history";

/**
 * Number of screens to go back to in the view (1: a train opened in place of its board). Structured content of
 * `ui/update-model-context` when it changes in the view, and host context when the user goes back in the browser.
 */
export const BACK_CONTEXT_KEY = "errance/back";

/** The chat keeps the screens of the view in the history of the browser. */
let hostHistory = false;
/** The depth last known by the host. */
let hostDepth = 0;

/** The view now has [depth] screens to go back to: told to a chat keeping them in the history of the browser. */
export function setBackDepth(depth: number): void {
  if (!hostHistory || depth === hostDepth) return;
  hostDepth = depth;
  connectedApp?.updateModelContext({ structuredContent: { [BACK_CONTEXT_KEY]: depth } }).catch(() => {
    // refused by the host: the button of the view still goes back
  });
}

const formButton = () => document.getElementById("form") as HTMLButtonElement | null;

/** Adds the button of the form to the header of the view, before its share button: hidden until its page hides its form. */
function addFormButton(): void {
  const share = shareButton();
  if (!share || formButton()) return;
  const button = document.createElement("button");
  button.id = "form";
  button.type = "button";
  button.className = "ghost icon";
  button.hidden = true;
  button.title = "Show the form";
  button.dataset.i18nTitle = "showForm";
  button.innerHTML =
    '<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/></svg>';
  share.before(button);
}

/** The page of the view shows the view only: its button to show the form. */
let formHidden = false;

/** Shows the button of the form when the view is on its page without its form, and the page can be told. */
function updateFormButton(): void {
  const button = formButton();
  if (button) button.hidden = !onPage || !formHidden || !connectedApp?.getHostCapabilities()?.updateModelContext?.structuredContent;
}

/** The tool of each kind of result with a page. */
const TOOL_OF_KIND: Record<string, string> = {
  departures: "departures",
  journey: "plan_journey",
  area: "explore_area",
  reachability: "reachability",
  rentals: "rentals",
  trip: "trip_details",
  routeDetails: "route_details",
};

/** The tool call of what the view shows, shared by its share button: the one of the host, then those of the view. */
let sharedCall: { tool?: string; args: Args } = { args: {} };
let onPage = false;
/** The App of the view, connected to its host: undefined before. */
let connectedApp: App | undefined;
/** The call last sent to the page, as JSON: the same one is not sent again. */
let sentShared: string | undefined;
/** The user acted in the view (a click, a key, a choice): what it shows from then on is changed by them. */
let userActed = false;
/** The call shared was completed by the view itself (the tab of a station…): still the one of the host. */
let sharedResolved = false;

/** Shows the share button when the server gives its public origin, the view is not on its page and it shows a tool call with a page. */
function updateShare(): void {
  const button = shareButton();
  if (!button) return;
  const origin = shareOrigin();
  button.hidden = onPage || !origin || !sharedCall.tool || !shareLink(origin, sharedCall.tool, sharedCall.args, language());
}

/**
 * The view now shows the result of [tool] called with [args] (a line opened on a map, a board of another tab): its share
 * button shares it. [resolved]: the call of the host completed by the view itself (the tab of a station, loaded after the
 * result), not a change of the user, even if they touched the view meanwhile (to scroll).
 */
export function setShared(tool: string, args: Args, resolved = false): void {
  sharedCall = { tool, args };
  sharedResolved = resolved;
  updateShare();
  sendShared();
}

/** On its page, the view tells it what it shows, which the page follows (its URL, its share panel). */
function sendShared(): void {
  if (!onPage || !connectedApp?.getHostCapabilities()?.updateModelContext?.structuredContent || !sharedCall.tool) return;
  const shared = { tool: sharedCall.tool, args: sharedCall.args, initial: !userActed || sharedResolved };
  const json = JSON.stringify(shared);
  if (json === sentShared) return;
  sentShared = json;
  connectedApp.updateModelContext({ structuredContent: { [SHARED_CONTEXT_KEY]: shared } }).catch(() => {
    // refused by the host: the page keeps the call it made
  });
}

/** Last tool call of the view, by the host or by the view itself: sent with a problem report. */
let lastCall: { tool?: string; args: Args } = { args: {} };

/** The language of the call of the host, given by the model; undefined when it gave none, as on the page of a view. */
let hostLanguage: unknown;

/** The views of the single page of the tools (app.html), each one a module loaded when the page knows it shows it. */
export type ViewName = "explorer" | "departures" | "itinerary" | "rentals";

/** The view of each tool rendered by the page. */
const VIEW_OF_TOOL: Record<string, ViewName> = {
  explore_area: "explorer",
  route_details: "explorer",
  reachability: "explorer",
  departures: "departures",
  trip_details: "departures",
  plan_journey: "itinerary",
  rentals: "rentals",
};

/** The view of a tool, else of the kind of its result: a host may not give the tool in its context. */
export function viewOf(tool: string | undefined, kind: unknown): ViewName | undefined {
  return (tool && VIEW_OF_TOOL[tool]) || (typeof kind === "string" ? VIEW_OF_TOOL[TOOL_OF_KIND[kind] ?? ""] : undefined);
}

/**
 * The App of the page, connected to its host before its view is known (see [startApp]), with the notifications received
 * meanwhile: taken by the view when it starts, which receives them then.
 */
let pendingApp: { app: App; input?: Record<string, unknown>; result?: Record<string, unknown> } | undefined;

/**
 * Starts the single page of the tools: one HTML resource for all of them, the hosts limiting the size of the views of an
 * app. Connects to the host, then loads the view of the tool shown, from the tool of the host context, else from its
 * input, else from the kind of its result: the view takes the App, and the notifications received meanwhile.
 */
export function startApp(views: Record<ViewName, () => Promise<unknown>>): App {
  const app = new App({ name: "MOTIS", version: "1.0.0" });
  const pending: NonNullable<typeof pendingApp> = { app };
  pendingApp = pending;
  // the errors of the page before its view (loading of its module), sent once connected
  trackErrors(app, () => ({ view: "app", host: hostName(app) }));
  let connected = false;
  let chosen = false;
  const choose = () => {
    if (!connected || chosen) return;
    const view = viewOf(app.getHostContext()?.toolInfo?.tool.name, pending.result?.structuredContent && (pending.result.structuredContent as Record<string, unknown>).kind);
    if (!view) {
      const result = pending.result as ToolResultLike | undefined;
      if (result) setStatus(result.isError ? failureText(result) : textOf(result), result.isError ? "error" : "info");
      return;
    }
    chosen = true;
    const title = t(`${view}.title` as MessageKey);
    for (const el of [document.querySelector("title"), document.getElementById("title")]) {
      if (!el) continue;
      el.dataset.i18n = `${view}.title`;
      el.textContent = title;
    }
    views[view]().catch((e: unknown) => setStatus(t("connectionFailed", { error: String(e) }), "error"));
  };
  translateDocument();
  setStatus(t("loading"), "loading");
  // set before connect() so that the initial tool input/result are not missed
  app.ontoolinput = (params) => {
    pending.input = params as Record<string, unknown>;
    choose();
  };
  app.ontoolresult = (result) => {
    pending.result = result as Record<string, unknown>;
    choose();
  };
  app.ontoolcancelled = () => setStatus(t("cancelled"), "error");
  app.onhostcontextchanged = (ctx) => applyPageContext(ctx);
  app
    .connect()
    .then(() => {
      connected = true;
      enableErrorReports(app);
      const ctx = app.getHostContext();
      if (ctx) applyPageContext(ctx);
      choose();
    })
    .catch((e: unknown) => setStatus(t("connectionFailed", { error: String(e) }), "error"));
  return app;
}

/**
 * Creates the view App, wires the host notifications, and connects to the host. In the single page ([startApp]), takes
 * its App, connected already, and receives the notifications it got before.
 */
export function startView(name: string, handlers: ViewHandlers): App {
  const pending = pendingApp;
  pendingApp = undefined;
  const app = pending?.app ?? new App({ name, version: "1.0.0" });
  if (pending) {
    // the handlers of the page removed first: replaced, the host SDK warns
    app.ontoolinput = undefined;
    app.ontoolresult = undefined;
    app.ontoolcancelled = undefined;
    app.onhostcontextchanged = undefined;
  }
  let lastArgs: Args = {};
  trackErrors(app, () => ({
    view: reportSource(name),
    tool: lastCall.tool,
    host: hostName(app),
    displayMode: document.documentElement.dataset.displayMode,
  }));
  installReport(
    app,
    () => ({
      view: reportSource(name),
      ...lastCall,
      host: hostName(app),
      displayMode: document.documentElement.dataset.displayMode,
    }),
    (message) => setStatus(message),
  );
  addFormButton();
  // static texts in the language of the browser until the host gives its locale
  translateDocument();
  if (statusEl()?.dataset.kind === "loading") setStatus(t("loading"), "loading");

  // handlers are set before connect() so that the initial tool input/result are not missed
  app.ontoolinput = (params) => {
    lastArgs = (params.arguments ?? {}) as Args;
    hostLanguage = lastArgs.language;
    lastCall = { tool: app.getHostContext()?.toolInfo?.tool.name, args: lastArgs };
    sharedCall = { tool: lastCall.tool, args: lastArgs };
    setStatus(t("loading"), "loading");
  };
  app.ontoolresult = (result) => {
    const r = result as ToolResultLike;
    if (r.isError) {
      setStatus(failureText(r), "error");
    } else if (r.structuredContent && typeof r.structuredContent.kind === "string") {
      setStatus("");
      // before the rendering: a view may hide it for what it shows
      if (handlers.refresh) showRefresh(true);
      // a new call of the host: what the view shows is its call again, until the user acts
      userActed = false;
      // a host without the tool in its context: the tool of the kind of its result
      setShared(sharedCall.tool ?? TOOL_OF_KIND[r.structuredContent.kind] ?? "", lastArgs);
      handlers.render(structuredData(r) as { kind: string }, lastArgs);
    } else {
      setStatus(textOf(r));
    }
  };
  app.ontoolcancelled = () => setStatus(t("cancelled"), "error");
  app.onhostcontextchanged = (ctx) => applyContext(ctx, handlers);

  const requestDisplayMode = async (mode: "inline" | "fullscreen") => {
    try {
      const result = await app.requestDisplayMode({ mode });
      setDisplayMode(result.mode, handlers);
    } catch {
      // display mode not supported: ignored
    }
  };
  // one refresh at a time: the icon turns until the view is loaded again
  refreshButton()?.addEventListener("click", async () => {
    const button = refreshButton()!;
    if (!handlers.refresh || button.getAttribute("aria-busy") === "true") return;
    button.setAttribute("aria-busy", "true");
    try {
      await handlers.refresh();
    } catch {
      // reported in the status bar
    } finally {
      button.removeAttribute("aria-busy");
    }
  });
  document.getElementById("fullscreen")?.addEventListener("click", () =>
    requestDisplayMode(isFullscreen() ? "inline" : "fullscreen"),
  );
  // the page of what the view shows, with its share panel, opened by the host: the sandbox of the view may block it
  shareButton()?.addEventListener("click", () => {
    const origin = shareOrigin();
    const url = origin && sharedCall.tool ? shareLink(origin, sharedCall.tool, sharedCall.args, language()) : undefined;
    if (url) app.openLink({ url }).catch(() => window.open(url, "_blank", "noopener"));
  });
  // the form of the page asked back: told to the page, which shows it
  formButton()?.addEventListener("click", () => {
    app.updateModelContext({ structuredContent: { [SHOW_FORM_CONTEXT_KEY]: true } }).catch(() => {
      // refused by the host: the page keeps the view only
    });
  });
  // the links (of the alerts) are opened by the host: the sandbox of the view may block them
  document.addEventListener("click", (event) => {
    const link = (event.target as Element | null)?.closest?.<HTMLAnchorElement>("a[data-link]");
    if (!link) return;
    event.preventDefault();
    event.stopPropagation();
    app.openLink({ url: link.href }).catch(() => window.open(link.href, "_blank", "noopener"));
  });
  // a click too: a screen reader activates a button without pointer nor key
  for (const type of ["pointerdown", "keydown", "click", "change"]) document.addEventListener(type, () => (userActed = true), { capture: true });
  // Escape leaves fullscreen: the keyboard focus is in the view, the host does not receive the key
  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape" && isFullscreen()) {
      void requestDisplayMode("inline");
    }
  });

  const connected = () => {
    connectedApp = app;
    const ctx = app.getHostContext();
    if (ctx) applyContext(ctx, handlers);
    enableReport(app);
    enableErrorReports(app);
  };
  if (pending) {
    // once the view is evaluated (its handlers may use what follows its call), before the next notification of the host
    void Promise.resolve().then(() => {
      connected();
      if (pending.input) app.ontoolinput?.(pending.input as Parameters<NonNullable<App["ontoolinput"]>>[0]);
      if (pending.result) app.ontoolresult?.(pending.result as Parameters<NonNullable<App["ontoolresult"]>>[0]);
    });
  } else {
    app
      .connect()
      .then(connected)
      .catch((e: unknown) => setStatus(t("connectionFailed", { error: String(e) }), "error"));
  }
  return app;
}

/**
 * Options of a server tool call: [quiet], no loading status (the view shows the loading where the result goes);
 * [background], a refresh the user did not ask: no loading status either, and a failure shown as a warning that the
 * data shown is not up to date, not as an error.
 */
export interface CallOptions {
  quiet?: boolean;
  background?: boolean;
}

/**
 * [args] with the language of the names of the stations: the one of the call of the host, else the one of the view. Without
 * it the server gives the names as written by the feeds: "Strasbourg Bahnhof" in the German one. Not in what the view
 * shares: the page has its own language.
 */
const withLanguage = (args: Args): Args => ({ ...args, language: args.language ?? hostLanguage ?? language() });

/**
 * Calls a server tool from the view and returns its structured content, and its text for the model.
 * A failure is thrown as an Error with a message in the language of the view (see [failure]), also shown in the status
 * bar: an error, or a warning that the data shown is not refreshed for a [CallOptions.background] call.
 */
export async function callToolResult<T>(app: App, name: string, args: Args, options: CallOptions = {}): Promise<{ data: T; text: string }> {
  if (!options.quiet && !options.background) setStatus(t("loading"), "loading");
  lastCall = { tool: name, args };
  let result: ToolResultLike;
  try {
    result = (await app.callServerTool({ name, arguments: withLanguage(args) })) as ToolResultLike;
  } catch (e) {
    // the host could not reach the server ("fetch failed"): the network lost, most often
    const detail = e instanceof Error ? e.message : String(e);
    throw failed(t(offline() ? "noNetwork" : "unreachable"), t("notRefreshedOffline"), detail, options);
  }
  if (result.isError || !result.structuredContent) {
    const detail = result.isError ? textOf(result) || t("toolFailed", { name }) : t("noData", { name });
    const reason = result.isError ? (failureReason(result._meta) ?? knownError(detail)) : undefined;
    throw failed(reason ?? t("requestFailed", { error: detail }), t("notRefreshed", { error: reason ?? detail }), detail, options);
  }
  setStatus("");
  return { data: structuredData(result) as T, text: textOf(result) };
}

/**
 * The failure of a call, shown in the status bar: [message] as an error, or [warning] for a background call. Its
 * [detail], as given by the host or the server, is kept as the cause, for the reports.
 */
function failed(message: string, warning: string, detail: string, options: CallOptions): Error {
  if (options.background) setStatus(warning, "warning");
  else setStatus(message, "error");
  return new Error(options.background ? warning : message, { cause: detail });
}

/**
 * Reason of a tool error that the server describes in its `_meta` (see core/.../ToolSupport.kt errorMeta, and
 * lambda/.../RequestGuard.kt), in the language of the view; undefined for the others, given as the server wrote them.
 */
function failureReason(meta: Record<string, unknown> | undefined): string | undefined {
  const unavailable = meta?.unavailable as { server?: string; retryAfterSeconds?: number } | undefined;
  if (unavailable?.server) {
    const { server, retryAfterSeconds: seconds } = unavailable;
    return seconds ? t("unavailableRetry", { server, seconds }) : t("unavailable", { server });
  }
  const rateLimited = meta?.rateLimited as { retryAfterSeconds?: number } | undefined;
  if (rateLimited?.retryAfterSeconds) return t("rateLimited", { seconds: rateLimited.retryAfterSeconds });
  return undefined;
}

/** The errors a user can meet, written in English by the server for the model, in the language of the view. */
function knownError(text: string): string | undefined {
  const place = /No place found for "([^"]*)"/.exec(text);
  if (place) return t("error.placeNotFound", { place: place[1] });
  const window = /outside of loaded timetable window \[(\d{4}-\d\d-\d\d) \d\d:\d\d, (\d{4}-\d\d-\d\d) \d\d:\d\d/.exec(text);
  if (window) {
    const date = (day: string, before = 0) =>
      new Date(Date.parse(`${day}T00:00:00Z`) - before).toLocaleDateString(hostLocale(), { timeZone: "UTC", day: "numeric", month: "long", year: "numeric" });
    // the end of the window is excluded
    return t("error.outsideTimetable", { from: date(window[1]), to: date(window[2], 60_000) });
  }
  if (/unknown feed id/i.test(text)) return t("error.noStop");
  // not a period too long ("'until' must be at most 24 h after 'time'"), whose dates are valid
  return /Invalid argument: '(time|until)' must be an ISO-8601/.test(text) ? t("error.time") : undefined;
}

/** The browser knows it has no network (false when it does not know). */
const offline = () => typeof navigator !== "undefined" && navigator.onLine === false;

/** Calls a server tool from the view and returns its structured content (see [callToolResult]). */
export async function callTool<T>(app: App, name: string, args: Args, options: CallOptions = {}): Promise<T> {
  return (await callToolResult<T>(app, name, args, options)).data;
}

/**
 * Tells the model what the view shows after a change made in the view, for the next turns (the host keeps the last
 * update only). Ignored by hosts without model context updates.
 */
export async function updateModelContext(app: App, text: string): Promise<void> {
  if (!app.getHostCapabilities()?.updateModelContext) return;
  try {
    await app.updateModelContext({ content: [{ type: "text", text }] });
  } catch {
    // update refused by the host: the view still works
  }
}
