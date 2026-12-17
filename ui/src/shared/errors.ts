// The unexpected errors of the scripts of the views (exceptions not caught, promises rejected without handler), sent
// without the user to the server tool report_error (reserved to the views): once each, at most MAX_SENT a page, without
// the arguments of the tools (what the user asked), the user not checking what is sent.
import type { App } from "@modelcontextprotocol/ext-apps";
import { language } from "./i18n";
import { reportContextText, type ReportContext } from "./report";

export const ERROR_TOOL = "report_error";

/** Bounds of the fields, those of the server tool (core/.../tools/ReportTools.kt). */
const MAX_MESSAGE_LENGTH = 500;
const MAX_STACK_LENGTH = 8000;
const MAX_CONTEXT_LENGTH = 4000;

/** Errors sent by a page at most: a loop failing sends a few, the server keeps each once an hour anyway. */
export const MAX_SENT = 3;

/** Errors of the browser, not of the views: an error of a script of another origin, the ResizeObserver loop. */
const IGNORED = [/^Script error\.?$/, /ResizeObserver loop/];

/** An error of the page, as sent. */
interface PageError {
  message: string;
  stack?: string;
}

let app: App | undefined;
let context: () => Omit<ReportContext, "args"> = () => ({ view: "app" });
let enabled = false;
let installed = false;
let sending = false;
const sent = new Set<string>();
const pending: PageError[] = [];

/**
 * Sends the unexpected errors of the page ([target]) through the App [current] once connected ([enableErrorReports]),
 * with what [describe] gives of the view; called again by the view taking the page, its context replacing the former.
 */
export function trackErrors(current: App, describe: () => Omit<ReportContext, "args">, target: Window = window): void {
  app = current;
  context = describe;
  if (installed) return;
  installed = true;
  target.addEventListener("error", (event) => record(event.error, event.message));
  target.addEventListener("unhandledrejection", (event) => record(event.reason));
}

/**
 * The App connected: the errors met before are sent, if the host lets the view call the tools of the server (capability
 * `serverTools`); none otherwise.
 */
export function enableErrorReports(current: App): void {
  app = current;
  enabled = !!current.getHostCapabilities()?.serverTools;
  const waiting = pending.splice(0);
  if (enabled) waiting.forEach(send);
}

/** Records an error, of an exception [error] or of its [message] only. */
export function record(error: unknown, message?: string): void {
  // an error of the sending itself is not sent again
  if (sending) return;
  const pageError = describe(error, message);
  if (!pageError || IGNORED.some((re) => re.test(pageError.message))) return;
  const key = `${pageError.message}\n${pageError.stack?.split("\n").find((line) => line.trim() && line.trim() !== pageError.message) ?? ""}`;
  if (sent.has(key) || sent.size >= MAX_SENT) return;
  sent.add(key);
  if (enabled) send(pageError);
  else pending.push(pageError);
}

function describe(error: unknown, message?: string): PageError | undefined {
  if (error instanceof Error) {
    return { message: `${error.name}: ${error.message}`.slice(0, MAX_MESSAGE_LENGTH), stack: error.stack?.slice(0, MAX_STACK_LENGTH) };
  }
  const text = textOf(error, message);
  return text ? { message: text.slice(0, MAX_MESSAGE_LENGTH) } : undefined;
}

/** The text of a value thrown that is not an Error: a string, else its JSON (an object, a number), else [message]. */
function textOf(value: unknown, message?: string): string | undefined {
  if (value === undefined || value === null) return message;
  if (typeof value === "string") return value;
  try {
    return JSON.stringify(value) ?? message;
  } catch {
    // a cycle: its type at least
    return Object.prototype.toString.call(value);
  }
}

function send(error: PageError): void {
  if (!app) return;
  const ctx = context();
  sending = true;
  try {
    app
      .callServerTool({
        name: ERROR_TOOL,
        arguments: {
          source: ctx.view,
          message: error.message,
          stack: error.stack,
          context: reportContextText(ctx).slice(0, MAX_CONTEXT_LENGTH),
          language: language(),
          host: ctx.host,
        },
      })
      .catch(() => {
        // not sent (host, network, limit): the error stays in the console of the browser
      });
  } catch {
    // the host refused the call at once: nothing more to do
  } finally {
    sending = false;
  }
}

/** For the tests: the state of a new page. */
export function resetErrors(): void {
  app = undefined;
  context = () => ({ view: "app" });
  enabled = false;
  installed = false;
  sending = false;
  sent.clear();
  pending.length = 0;
}
