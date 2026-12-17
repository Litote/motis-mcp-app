// "Report a problem" of the views: a panel under the header, sent to the server tool report_problem (reserved to the
// views), with what the view shows, checked and editable by the user before sending.
import type { App } from "@modelcontextprotocol/ext-apps";
import { hostLocaleTag, language, t } from "./i18n";
import { captureNode } from "./screenshot";

/** Bounds of the fields, those of the server tool (core/.../tools/ReportTools.kt). */
export const MAX_DESCRIPTION_LENGTH = 4000;
export const MAX_CONTEXT_LENGTH = 8000;
const MAX_CONTACT_LENGTH = 200;
const MAX_HOST_LENGTH = 100;

export const REPORT_TOOL = "report_problem";

/** What the view shows, for the report. */
export interface ReportContext {
  view: string;
  tool?: string;
  /** The arguments of the tool: left out of the errors sent without the user (errors.ts). */
  args?: Record<string, unknown>;
  host?: string;
  displayMode?: string;
}

/** Name and version of the host, as sent with a report. */
export function hostName(app: App): string | undefined {
  const host = app.getHostVersion();
  return host ? `${host.name} ${host.version}`.trim().slice(0, MAX_HOST_LENGTH) : undefined;
}

/** The context of a report as text: what the user checks and edits before sending. */
export function reportContextText(context: ReportContext): string {
  return [
    `view: ${context.view}`,
    context.tool && `tool: ${context.tool}`,
    context.args && `arguments: ${JSON.stringify(context.args)}`,
    `language: ${language()}`,
    hostLocaleTag() && `locale: ${hostLocaleTag()}`,
    context.host && `host: ${context.host}`,
    context.displayMode && `display: ${context.displayMode}`,
    typeof navigator === "undefined" ? undefined : `browser: ${navigator.userAgent}`,
  ]
    .filter(Boolean)
    .join("\n")
    .slice(0, MAX_CONTEXT_LENGTH);
}

const FLAG_ICON =
  '<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 15s1-1 4-1 5 2 8 2 4-1 4-1V3s-1 1-4 1-5-2-8-2-4 1-4 1z"/><path d="M4 22v-7"/></svg>';

const formHtml = (): string => `
  <h2 data-i18n="report.title">${t("report.title")}</h2>
  <label><span data-i18n="report.description">${t("report.description")}</span>
    <textarea name="description" rows="3" required maxlength="${MAX_DESCRIPTION_LENGTH}"
      data-i18n-placeholder="report.descriptionPlaceholder" placeholder="${t("report.descriptionPlaceholder")}"></textarea></label>
  <label><span data-i18n="report.contact">${t("report.contact")}</span>
    <input type="email" name="contact" maxlength="${MAX_CONTACT_LENGTH}" autocomplete="email"></label>
  <label><span data-i18n="report.context">${t("report.context")}</span>
    <textarea name="context" rows="5" maxlength="${MAX_CONTEXT_LENGTH}" spellcheck="false" dir="ltr"></textarea></label>
  <div class="report-screenshot">
    <p class="muted" data-i18n="report.screenshotCapturing" hidden>${t("report.screenshotCapturing")}</p>
    <label class="check" hidden><input type="checkbox" name="screenshot" checked>
      <span data-i18n="report.screenshot">${t("report.screenshot")}</span></label>
    <img alt="" hidden>
  </div>
  <p class="muted" data-i18n="report.privacy">${t("report.privacy")}</p>
  <p class="report-message" role="status" hidden></p>
  <div class="report-footer">
    <button type="button" class="ghost" data-action="cancel" data-i18n="report.cancel">${t("report.cancel")}</button>
    <button type="submit" class="primary" data-i18n="report.send">${t("report.send")}</button>
  </div>`;

/**
 * Shows the report button when the host lets the view call the tools of the server (capability `serverTools`, known
 * once connected): hidden otherwise, the report could not be sent.
 */
export function enableReport(app: App): void {
  const toggle = document.getElementById("report-toggle");
  if (toggle) toggle.hidden = !app.getHostCapabilities()?.serverTools;
}

/** Image of the view for a report, without the report panel nor the status bar; undefined when it cannot be drawn. */
export function captureView(): Promise<string | undefined> {
  const main = document.querySelector("main");
  if (!main) return Promise.resolve(undefined);
  return captureNode(main, (node) => node instanceof Element && (node.id === "report-form" || node.id === "status"));
}

/**
 * Adds the report button to the header of the view, hidden until [enableReport], and its panel under the header.
 * [context] gives what the view shows when the panel opens, and [capture] its image, shown in the panel and sent unless
 * the user unchecks it; [done] tells the view the report was sent.
 */
export function installReport(
  app: App,
  context: () => ReportContext,
  done: (message: string) => void,
  capture: () => Promise<string | undefined> = captureView,
): void {
  const header = document.querySelector("main > header");
  if (!header || document.getElementById("report-toggle")) return;

  const toggle = document.createElement("button");
  toggle.id = "report-toggle";
  toggle.type = "button";
  toggle.className = "ghost icon";
  toggle.dataset.i18nTitle = "report.button";
  toggle.title = t("report.button");
  toggle.hidden = true;
  toggle.setAttribute("aria-expanded", "false");
  toggle.setAttribute("aria-controls", "report-form");
  toggle.innerHTML = FLAG_ICON;
  header.insertBefore(toggle, header.querySelector(":scope > #fullscreen"));

  const form = document.createElement("form");
  form.id = "report-form";
  form.className = "report";
  form.hidden = true;
  form.innerHTML = formHtml();
  header.after(form);

  const field = (name: string) => form.elements.namedItem(name) as HTMLInputElement | HTMLTextAreaElement;
  const message = form.querySelector<HTMLElement>(".report-message")!;
  const send = form.querySelector<HTMLButtonElement>("button[type=submit]")!;
  const showMessage = (text: string) => {
    message.textContent = text;
    message.hidden = text === "";
  };

  // the image of the view when the panel opened: a capture takes a moment, the report waits for it
  const capturing = form.querySelector<HTMLElement>(".report-screenshot > p")!;
  const attach = form.querySelector<HTMLElement>(".report-screenshot > label")!;
  const thumbnail = form.querySelector<HTMLImageElement>(".report-screenshot > img")!;
  let screenshot: Promise<string | undefined> = Promise.resolve(undefined);
  const startCapture = () => {
    capturing.hidden = false;
    attach.hidden = true;
    thumbnail.hidden = true;
    const current = capture().catch(() => undefined);
    screenshot = current;
    void current.then((url) => {
      if (screenshot !== current) return;
      capturing.hidden = true;
      attach.hidden = !url;
      thumbnail.hidden = !url;
      if (url) thumbnail.src = url;
      else thumbnail.removeAttribute("src");
    });
  };
  const attached = form.querySelector<HTMLInputElement>("input[name=screenshot]")!;
  attached.addEventListener("change", () => thumbnail.classList.toggle("excluded", !attached.checked));

  const setOpen = (open: boolean) => {
    form.hidden = !open;
    toggle.setAttribute("aria-expanded", String(open));
    if (open) {
      // what the view shows now, the description kept from a previous opening
      field("context").value = reportContextText(context());
      showMessage("");
      attached.checked = true;
      thumbnail.classList.remove("excluded");
      startCapture();
      field("description").focus();
    }
  };
  toggle.addEventListener("click", () => setOpen(form.hidden !== false));
  form.querySelector("[data-action=cancel]")!.addEventListener("click", () => setOpen(false));

  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    const description = field("description").value.trim();
    if (!description || send.disabled) return;
    send.disabled = true;
    send.textContent = t("report.sending");
    try {
      const ctx = context();
      const contact = field("contact").value.trim();
      const image = attached.checked ? await screenshot : undefined;
      const result = (await app.callServerTool({
        name: REPORT_TOOL,
        arguments: {
          description,
          source: ctx.view,
          context: field("context").value.trim() || undefined,
          contact: contact || undefined,
          language: language(),
          host: ctx.host,
          screenshot: image,
        },
      })) as { isError?: boolean; content?: Array<{ type: string; text?: string }> };
      if (result.isError) throw new Error(result.content?.find((c) => c.type === "text")?.text ?? t("error"));
      form.reset();
      setOpen(false);
      done(t("report.sent"));
    } catch (e) {
      showMessage(t("report.failed", { error: e instanceof Error ? e.message : String(e) }));
    } finally {
      send.disabled = false;
      send.textContent = t("report.send");
    }
  });
}
