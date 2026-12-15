// Entry of the views without an assistant (/v/<view>, see Viewer.tsx): built apart from the chat, at a stable path
// (/viewer/viewer.js), loaded by the pages written by the server (core/…/render/ViewPages.kt).
import "../zod-config";
import { createRoot } from "react-dom/client";
import { applyLanguage, loadLanguage, showLanguage } from "../i18n";
import { applyTheme, showTheme } from "../theme";
import { BOT_HELP, EMBED_HELP, Viewer } from "./Viewer";
import { BotHelp } from "./BotHelp";
import { EmbedHelp } from "./EmbedHelp";
import { viewName } from "./views";
import styles from "../styles.css?inline";
import viewerStyles from "./viewer.css?inline";

// inlined: the page, written by the server, links no stylesheet of the build (hashed names)
const style = document.createElement("style");
style.textContent = styles + viewerStyles;
document.head.append(style);

const params = new URLSearchParams(window.location.search);
applyLanguage();
applyTheme();
// the theme and the language of the URL (an embedded view follows its site), not remembered
const theme = params.get("theme");
if (theme === "light" || theme === "dark") showTheme(theme);
// a language not translated: the one of the browser
if (!(await showLanguage(params.get("lang") ?? undefined))) await loadLanguage();

// the pages telling how to embed the views and how to ask the bot, else a view
const page = viewName(window.location);
createRoot(document.getElementById("root")!).render(page === EMBED_HELP ? <EmbedHelp /> : page === BOT_HELP ? <BotHelp /> : <Viewer />);
