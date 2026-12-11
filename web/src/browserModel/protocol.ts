/** The messages between the page (index.ts) and the worker of the model in the browser (worker.ts). */
import type { ChatMessage, ChatTool } from "../openrouter";

export type ToWorker =
  | { type: "load" }
  /** The state of the model after the system message and the tools computed ahead of the first question. */
  | { type: "prepare"; system: string; tools: ChatTool[] }
  | { type: "complete"; id: number; messages: ChatMessage[]; tools: ChatTool[]; maxTokens: number }
  | { type: "abort"; id: number };

export type FromWorker =
  /** Bytes of the model downloaded (or read from the cache of the browser). */
  | { type: "progress"; loaded: number; total: number }
  | { type: "ready" }
  /** The output of a completion so far. */
  | { type: "delta"; id: number; output: string }
  | { type: "done"; id: number; output: string }
  /** An error of the loading (no id) or of a completion. */
  | { type: "error"; id?: number; message: string };
