/**
 * The browser history of the views of the chat: a train opened in place of its board is an entry of the history, whose Back
 * shows the board again instead of leaving the chat. The views of a conversation share the history of the page: each entry
 * knows its view. (On its own page, /v, a view has the address of its train: see viewer/Viewer.tsx.)
 */

/** Key of the entries in `history.state`: their number, growing along the history. */
const STATE_KEY = "erranceView";

/** The most entries of one view: it is not trusted (sandbox), and must not fill the history. */
export const MAX_DEPTH = 10;

interface Entry {
  id: number;
  view: ViewHistory;
}

/** The entries still open in their view, the last one the most recent. */
let entries: Entry[] = [];
let listening = false;
/** Number of the entry shown. */
let current = 0;

/** Number of the current entry of the history: 0 before the first one of a view. */
function stateId(): number {
  const id = (window.history.state as Record<string, unknown> | null)?.[STATE_KEY];
  return typeof id === "number" ? id : 0;
}

function onPop(): void {
  const id = stateId();
  const back = id < current;
  current = id;
  const closed = entries.filter((entry) => entry.id > id);
  entries = entries.filter((entry) => entry.id <= id);
  for (const view of new Set(closed.map((entry) => entry.view))) view.onBack(view.depth());
  // an entry closed already in its view (its button, a conversation left, the page loaded again): the one before
  if (back && closed.length === 0 && id > 0) window.history.back();
}

/** The entries of one view: [onBack] is called with the depth to go back to, when the user goes back in the browser. */
export class ViewHistory {
  constructor(readonly onBack: (depth: number) => void) {}

  depth(): number {
    return entries.filter((entry) => entry.view === this).length;
  }

  /** The view now has [depth] screens to go back to: opened by the user, or left by the button of the view. */
  setDepth(depth: number): void {
    if (!listening) {
      listening = true;
      current = stateId();
      window.addEventListener("popstate", onPop);
    }
    for (let count = this.depth(); count < depth; count++) {
      current = stateId() + 1;
      window.history.pushState({ ...(window.history.state as object | null), [STATE_KEY]: current }, "");
      entries.push({ id: current, view: this });
    }
    let left = 0;
    for (let count = this.depth(); count > depth; count--) {
      const index = entries.findLastIndex((entry) => entry.view === this);
      // the entry shown is left too; under the one of another view, it stays, skipped by the next Back
      if (entries[index].id === stateId() - left) left++;
      entries.splice(index, 1);
    }
    if (left > 0) {
      current = stateId() - left;
      window.history.go(-left);
    }
  }

  /** The view is removed from the page. */
  close(): void {
    entries = entries.filter((entry) => entry.view !== this);
  }
}
