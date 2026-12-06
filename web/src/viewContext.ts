/**
 * Context sent by the views (ui/update-model-context), by tool call id: added to the system prompt of the chat
 * (agent.ts). Apart from the agent loop, so that a page showing views without an assistant (viewer/) does not load it.
 */
const viewContexts = new Map<string, string>();

export function setViewContext(toolCallId: string, text: string | null): void {
  if (text) viewContexts.set(toolCallId, text);
  else viewContexts.delete(toolCallId);
}

/** The contexts of the views shown. */
export function viewContextTexts(): string[] {
  return [...viewContexts.values()];
}
