/** Chat screen (loaded once logged in): assistant-ui thread, agent, model picker and quota. */
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import {
  AssistantRuntimeProvider,
  ComposerPrimitive,
  ErrorPrimitive,
  MessagePrimitive,
  ThreadPrimitive,
  useAui,
  useAuiState,
  useLocalRuntime,
  type ThreadMessage,
} from "@assistant-ui/react";
import { MarkdownTextPrimitive } from "@assistant-ui/react-markdown";
import remarkGfm from "remark-gfm";
import { createAgent, systemPrompt } from "./agent";
import { DEFAULT_TITLE, privacyPolicy } from "./config";
import { language, locale, suggestions, t, useLanguage, type MessageKey } from "./i18n";
import { LanguagePicker } from "./LanguagePicker";
import { ThemeButton } from "./ThemeButton";
import { useLocation } from "./location";
import {
  forgetKey,
  getFreeQuota,
  getKey,
  getSelectedModel,
  listModels,
  recommendedModel,
  recommendedPaidModels,
  freeFallbackModels,
  setSelectedModel,
  startLogin,
  type FreeQuota,
  type Model,
} from "./openrouter";
import {
  BROWSER_MODEL,
  BROWSER_MODEL_MB,
  BROWSER_MODEL_DATE,
  BROWSER_MODEL_NAME,
  isBrowserModel,
  isGpuError,
  isOpenRouterFallback,
  loadBrowserModel,
  setOpenRouterFallback,
  useBrowserModelSupport,
  prepareBrowserModel,
  leaveBrowserOnly,
  useBrowserModelState,
} from "./browserModel";
import { BROWSER_PROFILE, liteTools } from "./lite";
import { connectMcp, modelTools } from "./mcp";
import { AppendMessageContext, ToolCall } from "./ToolCall";
import { ReportButton } from "./ReportDialog";
import { copyOrDownload, reportContext, transcript } from "./transcript";

/** What a problem report says of the page, whatever it is about. */
const chatContext = () => ({
  page: `${window.location.origin}${window.location.pathname}`,
  locale: locale(),
  userAgent: navigator.userAgent,
});

function MarkdownText() {
  return <MarkdownTextPrimitive remarkPlugins={[remarkGfm]} className="markdown" />;
}

function UserMessage() {
  return (
    <MessagePrimitive.Root className="message user">
      <MessagePrimitive.Parts />
    </MessagePrimitive.Root>
  );
}

/**
 * Shown while the answer is running and nothing else moves: before the first streamed token, and while the model reads
 * the tool results (a running tool call has its own status, streamed text is visible).
 */
function Thinking() {
  useLanguage();
  const waiting = useAuiState((s) => {
    if (s.message.status?.type !== "running") return false;
    const last = s.message.content.at(-1);
    if (!last) return true;
    if (last.type === "tool-call") return last.result !== undefined;
    return last.type === "text" && !last.text;
  });
  if (!waiting) return null;
  return (
    <output className="thinking" aria-label={t("thinking")}>
      <span />
      <span />
      <span />
    </output>
  );
}

/** Models that answered the message (the selected one, or fallback ones, marked as such). */
function AnswerModels() {
  useLanguage();
  // a string, not an array: the selector must return a stable value
  const answered = useAuiState((s) => {
    const value = s.message.metadata?.custom?.models;
    return Array.isArray(value) ? value.join("\n") : "";
  });
  const fallbackFrom = useAuiState((s) => {
    const value = s.message.metadata?.custom?.fallbackFrom;
    return typeof value === "string" ? value : "";
  });
  if (!answered) return null;
  const label = answered
    .split("\n")
    .map((m) => (fallbackFrom && m !== fallbackFrom ? `${m} [${t("model.fallbackOf", { requested: fallbackFrom })}]` : m))
    .join(" → ");
  return (
    <div className="message-models" title={t("model.label")}>
      {label}
    </div>
  );
}

/** Report of a problem with this answer, once it ended: the context has its tool calls and the models that answered. */
function ReportAnswer() {
  useLanguage();
  const aui = useAui();
  const running = useAuiState((s) => s.message.status?.type === "running");
  if (running) return null;
  const context = () => {
    const message = aui.message.getState();
    const answered = message.metadata?.custom?.models;
    return reportContext([message], {
      ...chatContext(),
      model: Array.isArray(answered) && answered.length ? answered.join(" → ") : settingsRef.model,
    });
  };
  return (
    <div className="message-report">
      <ReportButton link context={context} />
    </div>
  );
}

function AssistantMessage() {
  return (
    <MessagePrimitive.Root className="message assistant">
      <MessagePrimitive.Parts components={{ Text: MarkdownText, tools: { Fallback: ToolCall } }} />
      <Thinking />
      <MessagePrimitive.Error>
        <ErrorPrimitive.Root className="message-error">
          <ErrorPrimitive.Message />
        </ErrorPrimitive.Root>
      </MessagePrimitive.Error>
      <AnswerModels />
      <ReportAnswer />
    </MessagePrimitive.Root>
  );
}

/** Whether the main pointer is a finger: the focus of a text field then opens a keyboard over half of the screen. */
const touchScreen = (): boolean => globalThis.matchMedia?.("(pointer: coarse)")?.matches ?? false;

/**
 * The text field of the questions: focused by itself with a keyboard, never on a touch screen, whose keyboard is closed
 * by a question sent (typed or suggested), to leave the screen to the answer.
 */
function QuestionInput() {
  const [touch] = useState(touchScreen);
  const input = useRef<HTMLTextAreaElement>(null);
  const messages = useAuiState((s) => s.thread.messages.length);
  useEffect(() => {
    if (touch && messages) input.current?.blur();
  }, [touch, messages]);
  return (
    <ComposerPrimitive.Input
      ref={input}
      className="composer-input"
      placeholder={t("composer.placeholder")}
      autoFocus={!touch}
    />
  );
}

/** The messages and the composer, [notice] between them. */
function Thread({ notice }: Readonly<{ notice?: ReactNode }>) {
  return (
    <ThreadPrimitive.Root className="thread">
      {/* the question sent goes to the top and the answer is not followed: the text written under a view does not
          push it out of the screen. No scroll on the first message either: no history is loaded, and its pending scroll
          to the bottom would follow the view growing */}
      <ThreadPrimitive.Viewport className="thread-viewport" turnAnchor="top" scrollToBottomOnInitialize={false}>
        <ThreadPrimitive.Empty>
          <div className="welcome">
            <h2>{t("welcome.title")}</h2>
            <p>{t("welcome.text")}</p>
            <div className="suggestions">
              {suggestions().map((suggestion) => (
                <ThreadPrimitive.Suggestion key={suggestion} prompt={suggestion} send className="suggestion">
                  {suggestion}
                </ThreadPrimitive.Suggestion>
              ))}
            </div>
          </div>
        </ThreadPrimitive.Empty>
        <ThreadPrimitive.Messages>
          {({ message }) => (message.role === "user" ? <UserMessage /> : <AssistantMessage />)}
        </ThreadPrimitive.Messages>
      </ThreadPrimitive.Viewport>
      {notice}
      <ComposerPrimitive.Root className="composer">
        <QuestionInput />
        <ThreadPrimitive.If running={false}>
          <ComposerPrimitive.Send className="composer-button">{t("composer.send")}</ComposerPrimitive.Send>
        </ThreadPrimitive.If>
        <ThreadPrimitive.If running>
          <ComposerPrimitive.Cancel className="composer-button">{t("composer.stop")}</ComposerPrimitive.Cancel>
        </ThreadPrimitive.If>
      </ComposerPrimitive.Root>
    </ThreadPrimitive.Root>
  );
}

/** The loading of the model in the browser, while it is not ready; a failure of the GPU is told by [GpuFailure]. */
function BrowserModelStatus() {
  const state = useBrowserModelState();
  if (state.status === "loading") {
    const percent = state.total ? Math.floor((100 * state.loaded) / state.total) : 0;
    return (
      <output className="browser-model-status">{t("browserModel.loading", { percent })}</output>
    );
  }
  if (state.status === "error" && !isGpuError(state.message)) {
    return (
      <span className="browser-model-status error" role="alert">
        {t("browserModel.error", { message: state.message })}{" "}
        <button type="button" onClick={loadBrowserModel}>
          {t("browserModel.retry")}
        </button>
      </span>
    );
  }
  return null;
}

/**
 * The GPU of the device failed to run the model in the browser: why there is no answer, and OpenRouter offered instead.
 * Never without the agreement of the user, as the conversation leaves the device: [onSwitch], or the option given
 * before ([OpenRouterFallback]), OpenRouter then answering already.
 */
function GpuFailure({ apiKey, onSwitch }: Readonly<{ apiKey: string | null; onSwitch(): void }>) {
  const state = useBrowserModelState();
  const support = useBrowserModelSupport();
  // chosen before on a device that cannot run it: nothing to retry
  const unsupported = support !== undefined && support !== "supported";
  const failure = state.status === "error" && isGpuError(state.message) ? state.message : undefined;
  if (!unsupported && !failure) return null;
  const answering = apiKey !== null && isOpenRouterFallback();
  let offer: MessageKey = "browserModel.gpuError.offer";
  if (answering) offer = "browserModel.gpuError.answering";
  else if (!apiKey) offer = "browserModel.gpuError.login";
  return (
    <div className="gpu-failure" role="alert" title={failure}>
      <p>
        {t("browserModel.gpuError")} {t(offer)}
      </p>
      {!answering && (
        <button type="button" className="primary" onClick={onSwitch}>
          {t("browserModel.switch")}
        </button>
      )}
      {!unsupported && (
        <button type="button" onClick={loadBrowserModel}>
          {t("browserModel.retry")}
        </button>
      )}
    </div>
  );
}

/** The model in the browser: its download started, then the state after the system prompt and the tools computed. */
function useBrowserModel(selected: boolean) {
  const supported = useBrowserModelSupport() === "supported";
  useEffect(() => {
    if (!selected || !supported) return;
    loadBrowserModel();
    connectMcp().then(
      (mcp) => prepareBrowserModel(systemPrompt(mcp.instructions), liteTools(modelTools(mcp), BROWSER_PROFILE)),
      () => {}, // the agent reports it at the first question
    );
  }, [selected, supported]);
}

/**
 * OpenRouter answering when the model in the browser cannot: an option with an OpenRouter key, else the login to
 * OpenRouter (the model in the browser kept selected).
 */
function OpenRouterFallback({ apiKey, onLoginError }: Readonly<{ apiKey: string | null; onLoginError(message: string): void }>) {
  const [enabled, setEnabled] = useState(isOpenRouterFallback);
  if (!apiKey) {
    return (
      <button
        type="button"
        title={t("model.browserFallbackTitle")}
        onClick={() => {
          setOpenRouterFallback(true);
          startLogin().catch((e: unknown) => onLoginError(e instanceof Error ? e.message : String(e)));
        }}
      >
        {t("browserModel.addOpenRouter")}
      </button>
    );
  }
  return (
    <label className="model-all" title={t("model.browserFallbackTitle")}>
      <input
        type="checkbox"
        checked={enabled}
        onChange={(e) => {
          setOpenRouterFallback(e.target.checked);
          setEnabled(e.target.checked);
        }}
      />{" "}
      {t("model.browserFallback")}
    </label>
  );
}

/** Free models, recommended paid models, or every model able to call tools; the model in the browser if it runs here. */
/** The day [iso] (YYYY-MM-DD) in the language of the interface, without the year: "29 déc.", "Dec 29". */
function modelDate(iso: string): string {
  return new Intl.DateTimeFormat(language(), { day: "numeric", month: "short", timeZone: "UTC" }).format(new Date(`${iso}T12:00:00Z`));
}

function ModelPicker({
  models,
  model,
  onSelect,
  browserOnly,
  title,
}: Readonly<{ models: Model[]; model: string; onSelect(id: string): void; browserOnly: boolean; title: string }>) {
  const [all, setAll] = useState(false);
  // offered where the browser runs it (WebGPU, shader-f16); kept listed while selected, its failure then shown
  const browserSupported = useBrowserModelSupport() === "supported";
  const free = models.filter((m) => m.free);
  const paid = all ? models.filter((m) => !m.free) : recommendedPaidModels(models);
  const listed = isBrowserModel(model) || [...free, ...paid].some((m) => m.id === model);
  const recommended = recommendedModel(models);
  return (
    <span className="model-picker">
      <select value={model} onChange={(e) => onSelect(e.target.value)} aria-label={t("model.label")}>
        {!listed && <option value={model}>{models.find((m) => m.id === model)?.name ?? model}</option>}
        {(browserSupported || isBrowserModel(model)) && (
          <optgroup label={t("model.browser")}>
            <option value={BROWSER_MODEL}>{t("model.browserName", { title, name: BROWSER_MODEL_NAME, date: modelDate(BROWSER_MODEL_DATE), mb: BROWSER_MODEL_MB })}</option>
          </optgroup>
        )}
        {!browserOnly && (
          <>
        <optgroup label={t("model.free")}>
          {free.map((m) => (
            <option key={m.id} value={m.id}>
              {m.name}
              {m.id === recommended ? t("model.recommended") : ""}
            </option>
          ))}
        </optgroup>
        <optgroup label={t(all ? "model.paidAll" : "model.paid")}>
          {paid.map((m) => (
            <option key={m.id} value={m.id}>
              {m.name}
            </option>
          ))}
        </optgroup>
          </>
        )}
      </select>
      {!browserOnly && (
        <label className="model-all" title={t("model.allTitle")}>
          <input type="checkbox" checked={all} onChange={(e) => setAll(e.target.checked)} /> {t("model.all")}
        </label>
      )}
    </span>
  );
}

/** Opt-in sharing of the position of the user with the model. */
function LocationButton() {
  const { status, toggle } = useLocation();
  return (
    <button
      type="button"
      className={`location ${status}`}
      aria-pressed={status === "on" || status === "locating"}
      title={t(`location.${status}`)}
      onClick={toggle}
    >
      {t("location.button")}
    </button>
  );
}

/** Copies the conversation in Markdown (context, messages, tool calls), to describe a bug. */
function ExportButton({ messages, model }: Readonly<{ messages(): readonly ThreadMessage[]; model: string }>) {
  const empty = useAuiState((s) => s.thread.isEmpty);
  const [done, setDone] = useState<"copied" | "downloaded" | null>(null);
  useEffect(() => {
    if (!done) return;
    const timer = setTimeout(() => setDone(null), 2000);
    return () => clearTimeout(timer);
  }, [done]);
  const exportConversation = async () => {
    const text = transcript(messages(), {
      page: `${window.location.origin}${window.location.pathname}`,
      model,
      locale: locale(),
      userAgent: navigator.userAgent,
      date: new Date(),
    });
    setDone((await copyOrDownload(text)) ? "copied" : "downloaded");
  };
  return (
    <button type="button" disabled={empty} title={t("export.title")} onClick={() => void exportConversation()}>
      {done ? t(`export.${done}`) : t("export.button")}
    </button>
  );
}

/**
 * The settings and the actions of the header: in line on a wide screen; on a narrow one, folded under a button until
 * asked (styles.css), and again by a question sent.
 */
function HeaderActions({ children }: Readonly<{ children: ReactNode }>) {
  const [open, setOpen] = useState(false);
  const messages = useAuiState((s) => s.thread.messages.length);
  useEffect(() => {
    if (messages) setOpen(false);
  }, [messages]);
  return (
    <>
      <button
        type="button"
        className="header-menu"
        aria-expanded={open}
        aria-controls="header-actions"
        onClick={() => setOpen(!open)}
      >
        {t("menu.options")}
      </button>
      <div id="header-actions" className={open ? "header-actions open" : "header-actions"}>
        {children}
      </div>
    </>
  );
}

/** Current model settings, read by the agent at each run. */
const settingsRef: { model: string; models: Model[] } = { model: recommendedModel([]), models: [] };

interface ChatProps {
  /** Null without an OpenRouter account: the model in the browser only. */
  apiKey: string | null;
  title?: string;
  /** With the link to the privacy policy of the chat (see WebConfig). */
  legalPages?: boolean;
  /** The login to OpenRouter that failed on the way back to the chat, without an account until then. */
  loginError?: string | null;
}

export default function Chat({ apiKey, title = DEFAULT_TITLE, legalPages = false, loginError = null }: Readonly<ChatProps>) {
  // the header and the thread (not memoized) follow the language chosen; the messages subscribe themselves
  useLanguage();
  const [models, setModels] = useState<Model[]>([]);
  // the model chosen by the user, else the recommended one, which follows the models listed
  const [chosen, setChosen] = useState(getSelectedModel);
  // without an OpenRouter account: the model in the browser only
  const model = apiKey ? (chosen ?? recommendedModel(models)) : BROWSER_MODEL;
  useBrowserModel(isBrowserModel(model));
  // the login started from the chat, that failed before leaving the page
  const [startError, setStartError] = useState<string | null>(null);
  const shownLoginError = startError ?? loginError;
  const [quota, setQuota] = useState<FreeQuota | null>(null);

  const refreshQuota = useCallback(() => {
    if (apiKey) getFreeQuota(apiKey).then(setQuota, () => setQuota(null));
  }, [apiKey]);

  useEffect(() => {
    // without an OpenRouter account, nothing is asked to OpenRouter: its models are not offered
    if (apiKey) listModels().then(setModels, () => setModels([]));
    refreshQuota();
  }, [apiKey, refreshQuota]);

  // The adapter reads the current model through refs to the state, so it is created once
  const settings = useMemo(() => ({ model, models }), [model, models]);
  const agent = useMemo(
    () =>
      createAgent({
        key: getKey,
        model: () => settingsRef.model,
        // free models fall back on other free models when their provider is rate limited
        fallbackModels: () => freeFallbackModels(settingsRef.model, settingsRef.models),
        // the model in the browser falls back on the recommended free model of OpenRouter, if the user wants it
        browserFallback: () => {
          if (!isOpenRouterFallback()) return null;
          const recommended = recommendedModel(settingsRef.models);
          return { model: recommended, fallbackModels: freeFallbackModels(recommended, settingsRef.models) };
        },
        onRunEnd: refreshQuota,
      }),
    [refreshQuota],
  );
  settingsRef.model = settings.model;
  settingsRef.models = settings.models;

  const runtime = useLocalRuntime(agent);
  const append = useCallback((text: string) => runtime.thread.append(text), [runtime]);

  // the recommended model taken back is not kept as a choice: the selection follows the evaluation again
  const selectModel = (id: string) => {
    const choice = id === recommendedModel(models) ? null : id;
    setSelectedModel(choice);
    setChosen(choice);
  };

  // from the model in the browser, that the GPU cannot run, to the recommended model of OpenRouter
  const switchToOpenRouter = () => {
    if (!apiKey) {
      setSelectedModel(null);
      startLogin().catch((e: unknown) => setStartError(e instanceof Error ? e.message : String(e)));
      return;
    }
    const recommended = recommendedModel(models);
    selectModel(recommended);
    // the question left without an answer asked again (the agent reads the model now, before the next render)
    settingsRef.model = recommended;
    const { messages, isRunning } = runtime.thread.getState();
    const last = messages.at(-1);
    const question = messages.findLast((message) => message.role === "user");
    if (question && !isRunning && last?.status?.type === "incomplete") runtime.thread.startRun({ parentId: question.id });
  };

  return (
    <AssistantRuntimeProvider runtime={runtime}>
      <AppendMessageContext.Provider value={append}>
        <header className="header">
          <h1>{title}</h1>
          <BrowserModelStatus />
          {shownLoginError && (
            <span className="browser-model-status error" role="alert">
              {shownLoginError}
            </span>
          )}
          <HeaderActions>
            <ModelPicker models={models} model={model} onSelect={selectModel} browserOnly={!apiKey} title={title} />
            {isBrowserModel(model) && <OpenRouterFallback apiKey={apiKey} onLoginError={setStartError} />}
            <LocationButton />
            <ExportButton messages={() => runtime.thread.getState().messages} model={model} />
            <ReportButton
              context={() =>
                reportContext(runtime.thread.getState().messages, { ...chatContext(), model })
              }
            />
            {quota && (
              <span className="quota" title={t("quota.title")}>
                {t("quota.left", { count: quota.remaining, limit: quota.limit })}
              </span>
            )}
            {legalPages && (
              <a className="header-link" href={privacyPolicy("chat", language())} target="_blank" rel="noreferrer">
                {t("legal.privacy")}
              </a>
            )}
            <ThemeButton />
            <LanguagePicker />
            {apiKey ? (
              <button
                type="button"
                onClick={() => {
                  forgetKey();
                  window.location.reload();
                }}
              >
                {t("logout")}
              </button>
            ) : (
              <button
                type="button"
                onClick={() => {
                  // no account to log out of: back to the choice of the home page (OpenRouter, then its recommended model)
                  leaveBrowserOnly();
                  setSelectedModel(null);
                  window.location.reload();
                }}
              >
                {t("backHome")}
              </button>
            )}
          </HeaderActions>
        </header>
        {/* the main landmark of the page, for the screen readers */}
        <main className="chat-main">
          <Thread notice={isBrowserModel(model) && <GpuFailure apiKey={apiKey} onSwitch={switchToOpenRouter} />} />
        </main>
      </AppendMessageContext.Provider>
    </AssistantRuntimeProvider>
  );
}

