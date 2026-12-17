// The unexpected errors of the scripts of the views (exceptions not caught, promises rejected without handler), sent
// without the user to the server tool report_error (reserved to the views): once each, at most MAX_SENT a page, without
// the arguments of the tools (what the user asked), the user not checking what is sent.
import type { App } from "@modelcontextprotocol/ext-apps";
import { language } from "./i18n";
import { pageError, SentErrors, type PageError } from "./pageError";
import { reportContextText, type ReportContext } from "./report";

export const ERROR_TOOL = "report_error";

/** Bound of the context, that of the server tool (core/.../tools/ReportTools.kt). */
const MAX_CONTEXT_LENGTH = 4000;

let app: App | undefined;
let context: () => Omit<ReportContext, "args"> = () => ({ view: "app" });
let enabled = false;
let installed = false;
let sending = false;
const sent = new SentErrors();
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
  const described = pageError(error, message);
  if (!described || !sent.admit(described)) return;
  if (enabled) send(described);
  else pending.push(described);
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
