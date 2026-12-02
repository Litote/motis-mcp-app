import { useEffect, useId, useRef, useState, type SubmitEvent } from "react";
import { createPortal } from "react-dom";
import { language, t } from "./i18n";
import { callTool, connectMcp } from "./mcp";

/** Bounds of the fields, those of the server tool (server/.../tools/ReportTools.kt). */
const MAX_DESCRIPTION_LENGTH = 4000;
const MAX_CONTEXT_LENGTH = 8000;
const MAX_CONTACT_LENGTH = 200;

/** Tool of the server keeping the problem reports, reserved to the views and the chat (not offered to the model). */
export const REPORT_TOOL = "report_problem";

/** Sends a problem report to the MCP server: its text when refused. */
async function sendReport(args: Record<string, unknown>): Promise<void> {
  const result = await callTool(await connectMcp(), REPORT_TOOL, args);
  if (result.isError) {
    const text = result.content?.find((content) => content.type === "text");
    throw new Error(text?.type === "text" ? text.text : `${REPORT_TOOL} failed`);
  }
}

/**
 * Form of a problem report, over the page: the description, an optional e-mail address, and the [context] (what the
 * chat shows), checked and editable by the user before sending.
 */
function ReportDialog({ context, onClose, onSent }: Readonly<{ context: string; onClose(): void; onSent(): void }>) {
  const id = useId();
  const [description, setDescription] = useState("");
  const [contact, setContact] = useState("");
  const [edited, setEdited] = useState(context);
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const first = useRef<HTMLTextAreaElement>(null);

  // the latest onClose, without opening the form again when the page renders it again
  const closeRef = useRef(onClose);
  closeRef.current = onClose;

  useEffect(() => {
    first.current?.focus();
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") closeRef.current();
    };
    document.addEventListener("keydown", onKey);
    return () => document.removeEventListener("keydown", onKey);
  }, []);

  const submit = async (event: SubmitEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!description.trim() || sending) return;
    setSending(true);
    setError(null);
    try {
      await sendReport({
        description: description.trim(),
        source: "web",
        context: edited.trim() || undefined,
        contact: contact.trim() || undefined,
        language: language(),
      });
      onSent();
    } catch (e) {
      setError(t("report.failed", { error: e instanceof Error ? e.message : String(e) }));
    } finally {
      setSending(false);
    }
  };

  return (
    <div className="report-backdrop">
      <form className="report-dialog" role="dialog" aria-modal="true" aria-labelledby={`${id}-title`} onSubmit={(e) => void submit(e)}>
        <h2 id={`${id}-title`}>{t("report.title")}</h2>
        <label>
          {t("report.description")}
          <textarea
            ref={first}
            rows={4}
            required
            maxLength={MAX_DESCRIPTION_LENGTH}
            placeholder={t("report.descriptionPlaceholder")}
            value={description}
            onChange={(e) => setDescription(e.target.value)}
          />
        </label>
        <label>
          {t("report.contact")}
          <input
            type="email"
            autoComplete="email"
            maxLength={MAX_CONTACT_LENGTH}
            value={contact}
            onChange={(e) => setContact(e.target.value)}
          />
        </label>
        <label>
          {t("report.context")}
          <textarea
            className="report-context"
            rows={7}
            dir="ltr"
            spellCheck={false}
            maxLength={MAX_CONTEXT_LENGTH}
            value={edited}
            onChange={(e) => setEdited(e.target.value)}
          />
        </label>
        <p className="report-privacy">{t("report.privacy")}</p>
        {error && (
          <p className="report-error" role="alert">
            {error}
          </p>
        )}
        <div className="report-actions">
          <button type="button" onClick={onClose}>
            {t("report.cancel")}
          </button>
          <button type="submit" className="primary" disabled={sending || !description.trim()}>
            {sending ? t("report.sending") : t("report.send")}
          </button>
        </div>
      </form>
    </div>
  );
}

/**
 * Button opening the report form, [context] read when it opens; once sent, the button says thanks for a few seconds.
 * [link]: shown as a link (the legal links of the home page) rather than a button.
 */
export function ReportButton({ context, link = false }: Readonly<{ context: () => string; link?: boolean }>) {
  const [open, setOpen] = useState<string | null>(null);
  const [sent, setSent] = useState(false);
  useEffect(() => {
    if (!sent) return;
    const timer = setTimeout(() => setSent(false), 4000);
    return () => clearTimeout(timer);
  }, [sent]);
  const close = () => setOpen(null);
  return (
    <>
      <button
        type="button"
        className={link ? "link-button" : undefined}
        title={t("report.button")}
        aria-live="polite"
        onClick={() => setOpen(context())}
      >
        {sent ? t("report.sent") : t("report.button")}
      </button>
      {/* over the page, out of the element of the button (a paragraph of the home page, the header of the chat) */}
      {open !== null &&
        createPortal(
          <ReportDialog
            context={open}
            onClose={close}
            onSent={() => {
              setOpen(null);
              setSent(true);
            }}
          />,
          document.body,
        )}
    </>
  );
}
