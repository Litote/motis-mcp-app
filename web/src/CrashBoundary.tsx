import { Component, type ReactNode } from "react";
import { t } from "./i18n";

interface CrashBoundaryProps {
  page: "chat" | "viewer";
  report?: ReactNode;
  children: ReactNode;
}

/**
 * The page shown when the rendering of [children] fails (an exception not caught by a component): rather than a blank
 * page, a message and a button reloading the page. The error is reported by the option `onCaughtError` of the root
 * (see errorReport.ts). [page]: the chat, whose conversation a reload loses, or a page /v.
 * [report]: a button reporting the problem, next to the reload.
 */
export class CrashBoundary extends Component<CrashBoundaryProps, { crashed: boolean }> {
  state = { crashed: false };

  static getDerivedStateFromError(): { crashed: boolean } {
    return { crashed: true };
  }

  render(): ReactNode {
    if (!this.state.crashed) return this.props.children;
    return (
      <div className="crash" role="alert">
        <h1>{t("crash.title")}</h1>
        <p>{t(this.props.page === "chat" ? "crash.chat" : "crash.page")}</p>
        <div className="crash-actions">
          <button type="button" onClick={() => location.reload()}>
            {t("crash.reload")}
          </button>
          {this.props.report}
        </div>
      </div>
    );
  }
}
