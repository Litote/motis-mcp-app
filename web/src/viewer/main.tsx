// Entry of the views without an assistant (/v/<view>, see Viewer.tsx): built apart from the chat, at a stable path
// (/viewer/viewer.js), loaded by the pages written by the server (core/…/render/ViewPages.kt).
import "../zod-config";
import type { ComponentType } from "react";
import { createRoot } from "react-dom/client";
import { applyLanguage, loadLanguage, showLanguage } from "../i18n";
import { CrashBoundary } from "../CrashBoundary";
import { reportRenderError, trackErrors } from "../errorReport";
import { applyTheme, showTheme } from "../theme";
import { BOT_HELP, BOT_INSTALL, EMBED_HELP, Viewer } from "./Viewer";
import { BotHelp } from "./BotHelp";
import { BotInstall } from "./BotInstall";
import { EmbedHelp } from "./EmbedHelp";
import { viewName } from "./views";
import styles from "../styles.css?inline";
import viewerStyles from "./viewer.css?inline";

// inlined: the page, written by the server, links no stylesheet of the build (hashed names)
const style = document.createElement("style");
style.textContent = styles + viewerStyles;
document.head.append(style);

// the unexpected errors sent to the server, from the start
trackErrors("viewer");

const params = new URLSearchParams(window.location.search);
applyLanguage();
applyTheme();
// the theme and the language of the URL (an embedded view follows its site), not remembered
const theme = params.get("theme");
if (theme === "light" || theme === "dark") showTheme(theme);
// a language not translated: the one of the browser
if (!(await showLanguage(params.get("lang") ?? undefined))) await loadLanguage();

// the pages telling how to embed the views and how to ask the bot, else a view
const HELP_PAGES = new Map<string | undefined, ComponentType>([
  [EMBED_HELP, EmbedHelp],
  [BOT_HELP, BotHelp],
  [BOT_INSTALL, BotInstall],
]);
const Page = HELP_PAGES.get(viewName(window.location)) ?? Viewer;
// an error of the rendering: reported, and a message rather than a blank page
createRoot(document.getElementById("root")!, { onCaughtError: reportRenderError, onUncaughtError: reportRenderError }).render(
  <CrashBoundary page="viewer">
    <Page />
  </CrashBoundary>,
);
