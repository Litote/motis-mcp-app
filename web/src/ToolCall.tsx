import { Component, Suspense, createContext, useContext, useEffect, useState, type ComponentProps, type ReactNode } from "react";
import type { ToolCallMessagePartProps } from "@assistant-ui/react";
import type { CallToolResult } from "@modelcontextprotocol/client";
import { connectMcp } from "./mcp";
import { t, useLanguage } from "./i18n";
import { lazyRetry } from "./lazyRetry";
import { toolUiResourceUri } from "./mcp-apps";

// AppBridge loaded with the first view; the page is not reloaded if it fails, the conversation would be lost
const loadView = () => lazyRetry(() => import("./McpAppView").then((module) => module.McpAppView));
// loaded once for all the views; replaced when it fails, as React keeps the failure for good
let sharedView = loadView();

interface ViewBoundaryProps {
  children: ReactNode;
  /** The view failed: before its message is shown. */
  onFailed(): void;
  onRetry(): void;
}

/**
 * A view that fails (its download, its rendering): a message in its place, the conversation kept, with a button trying
 * again. The error is reported by the option `onCaughtError` of the root, as the ones of CrashBoundary.
 */
class ViewBoundary extends Component<ViewBoundaryProps, { error: string | null }> {
  state = { error: null };

  static getDerivedStateFromError(error: unknown): { error: string } {
    return { error: error instanceof Error ? error.message : String(error) };
  }

  componentDidCatch(): void {
    this.props.onFailed();
  }

  render(): ReactNode {
    const { error } = this.state;
    if (error === null) return this.props.children;
    return (
      <div className="view-error" role="alert">
        <p>{t("view.unavailable", { error })}</p>
        <button type="button" onClick={this.props.onRetry}>
          {t("viewer.retry")}
        </button>
      </div>
    );
  }
}

/** The view of a result, loaded with the first one: its failure stays in its place. */
function ChatView(props: Readonly<ComponentProps<typeof sharedView>>) {
  const [{ View, attempt }, setCurrent] = useState(() => ({ View: sharedView, attempt: 0 }));
  return (
    <ViewBoundary
      key={attempt}
      onFailed={() => {
        // once for the views that failed together
        if (sharedView === View) sharedView = loadView();
      }}
      onRetry={() => setCurrent({ View: sharedView, attempt: attempt + 1 })}
    >
      <Suspense fallback={<div className="view view-loading" />}>
        <View {...props} />
      </Suspense>
    </ViewBoundary>
  );
}

/** Sends a user message to the thread: used by the views (ui/message). */
export const AppendMessageContext = createContext<(text: string) => void>(() => undefined);

function useHasView(toolName: string): boolean {
  const [hasView, setHasView] = useState(false);
  useEffect(() => {
    let active = true;
    connectMcp()
      .then((mcp) => {
        const tool = mcp.tools.get(toolName);
        if (active) setHasView(!!tool && !!toolUiResourceUri(tool));
      })
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, [toolName]);
  return hasView;
}

/** A tool call of the assistant: status line (arguments and result, errors included, on demand), then the view of the result when the tool has one. */
export function ToolCall({ toolCallId, toolName, args, argsText, result, isError, status }: ToolCallMessagePartProps) {
  useLanguage();
  const append = useContext(AppendMessageContext);
  const hasView = useHasView(toolName);
  const mcpResult = result as CallToolResult | undefined;
  const running = status.type === "running" || mcpResult === undefined;

  let toolStatus = "done";
  if (running) toolStatus = "running";
  else if (isError) toolStatus = "error";

  return (
    <div className="tool-call">
      <details className="tool-call-header">
        <summary>
          <span className={`tool-status ${toolStatus}`} />
          <code>{toolName}</code>
          {running && <span className="tool-running">{t("tool.running")}</span>}
        </summary>
        <div className="tool-call-label">{t("tool.arguments")}</div>
        <pre>{argsText || JSON.stringify(args, null, 2)}</pre>
        {mcpResult && (
          <>
            <div className="tool-call-label">{t("tool.result")}</div>
            <pre>{JSON.stringify(mcpResult, null, 2)}</pre>
          </>
        )}
      </details>
      {hasView && mcpResult && !isError && (
        <ChatView
          toolCallId={toolCallId}
          toolName={toolName}
          args={args as Record<string, unknown>}
          result={mcpResult}
          onMessage={append}
        />
      )}
    </div>
  );
}
