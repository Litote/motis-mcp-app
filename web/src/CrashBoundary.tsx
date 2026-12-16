import { Component, type ReactNode } from "react";
import { t } from "./i18n";

/**
 * The page shown when the rendering of [children] fails (an exception not caught by a component): rather than a blank
 * page, a message and a button reloading the page. The error is reported by the option `onCaughtError` of the root
 * (see errorReport.ts). [page]: the chat, whose conversation a reload loses, or a page /v.
 */
export class CrashBoundary extends Component<{ page: "chat" | "viewer"; children: ReactNode }, { crashed: boolean }> {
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
        <button type="button" onClick={() => location.reload()}>
          {t("crash.reload")}
        </button>
      </div>
    );
  }
}
