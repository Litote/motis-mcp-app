import "./zod-config";
import { createRoot } from "react-dom/client";
import { App, CrashReport } from "./App";
import { CrashBoundary } from "./CrashBoundary";
import { reportRenderError, trackErrors } from "./errorReport";
import { applyLanguage, loadLanguage } from "./i18n";
import { applyTheme } from "./theme";
import "./styles.css";

// the unexpected errors sent to the server, from the start
trackErrors("web");
applyLanguage();
// the theme chosen from the first render
applyTheme();

// the texts in the language of the browser from the first render (a chunk of a few kB, English if it fails)
await loadLanguage();

// No StrictMode: its double effects would set up each view twice (one AppBridge per tool call)
// an error of the rendering: reported, and a message rather than a blank page
createRoot(document.getElementById("root")!, { onCaughtError: reportRenderError, onUncaughtError: reportRenderError }).render(
  <CrashBoundary page="chat" report={<CrashReport />}>
    <App />
  </CrashBoundary>,
);
