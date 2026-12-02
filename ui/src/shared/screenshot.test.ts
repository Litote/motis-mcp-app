import { afterEach, describe, expect, it, vi } from "vitest";
import { captureNode } from "./screenshot";

const mocks = vi.hoisted(() => ({ domToCanvas: vi.fn() }));
vi.mock("modern-screenshot", () => ({ domToCanvas: mocks.domToCanvas }));

const rect = (width: number, height: number) => ({ width, height }) as DOMRect;

describe("captureNode", () => {
  afterEach(() => vi.restoreAllMocks());

  it("draws the node without the children left out nor their height, as a JPEG", async () => {
    document.body.innerHTML = `<main style="row-gap: 12px"><header></header><form id="report"></form><div id="content"></div></main>`;
    const main = document.querySelector("main")!;
    vi.spyOn(main, "getBoundingClientRect").mockReturnValue(rect(2560, 900));
    vi.spyOn(document.getElementById("report")!, "getBoundingClientRect").mockReturnValue(rect(2560, 300));
    const jpeg = "data:image/jpeg;base64,AAAA";
    mocks.domToCanvas.mockResolvedValue({ width: 1280, height: 294, toDataURL: () => jpeg });
    const excluded = (node: Node) => node instanceof Element && node.id === "report";

    expect(await captureNode(main, excluded)).toBe(jpeg);
    const options = mocks.domToCanvas.mock.calls[0][1];
    expect(options.height).toBe(900 - 300 - 12);
    expect(options.scale).toBe(0.5);
    expect(options.filter(document.getElementById("report"))).toBe(false);
    expect(options.filter(document.getElementById("content"))).toBe(true);
  });

  it("draws nothing for a node not laid out", async () => {
    document.body.innerHTML = "<main></main>";
    expect(await captureNode(document.querySelector("main")!, () => false)).toBeUndefined();
    expect(mocks.domToCanvas).not.toHaveBeenCalled();
  });
});
