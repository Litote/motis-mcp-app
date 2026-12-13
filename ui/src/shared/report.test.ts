import type { App } from "@modelcontextprotocol/ext-apps";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { reportSource } from "./app";
import { setLocale } from "./i18n";
import { enableReport, installReport, reportContextText, type ReportContext } from "./report";

const context: ReportContext = {
  view: "departures",
  tool: "departures",
  args: { stop: "Lyon Part-Dieu", count: 5 },
  host: "Claude 1.2",
  displayMode: "inline",
};

function fakeApp(result: unknown = { content: [{ type: "text", text: "Report r1 received" }] }, serverTools: boolean = true) {
  const callServerTool = vi.fn().mockResolvedValue(result);
  const getHostCapabilities = () => (serverTools ? { serverTools: {} } : {});
  return { app: { callServerTool, getHostCapabilities } as unknown as App, callServerTool };
}

const form = () => document.getElementById("report-form") as HTMLFormElement;
const toggle = () => document.getElementById("report-toggle") as HTMLButtonElement;
const field = (name: string) => form().elements.namedItem(name) as HTMLTextAreaElement;
const flush = () => new Promise((resolve) => setTimeout(resolve, 0));

describe("report", () => {
  beforeEach(() => {
    document.body.innerHTML = `<main><header><div class="titles"></div><button id="fullscreen"></button></header><div id="content"></div></main>`;
  });

  it("gives the context as text, the arguments in JSON", () => {
    const text = reportContextText(context);
    expect(text).toContain("view: departures\ntool: departures\n");
    expect(text).toContain('arguments: {"stop":"Lyon Part-Dieu","count":5}');
    expect(text).toContain("host: Claude 1.2");
    expect(reportContextText({ view: "rentals", args: {} })).not.toContain("tool:");
  });

  it("gives the locale of the host as it gave it", () => {
    setLocale("en_US");
    try {
      expect(reportContextText(context)).toContain("language: en\nlocale: en_US\n");
    } finally {
      setLocale(undefined);
    }
    expect(reportContextText(context)).not.toContain("locale:");
  });

  it("names the source of a view from its name", () => {
    expect(reportSource("MOTIS departures")).toBe("departures");
    expect(reportSource("MOTIS journey planner")).toBe("journey-planner");
    expect(reportSource("MOTIS map explorer")).toBe("map-explorer");
  });

  it("shows the button only when the host lets the view call the tools of the server", () => {
    installReport(fakeApp().app, () => context, () => {});
    expect(toggle().hidden).toBe(true);
    enableReport(fakeApp(undefined, false).app);
    expect(toggle().hidden).toBe(true);
    enableReport(fakeApp().app);
    expect(toggle().hidden).toBe(false);
  });

  it("opens a panel under the header, with the context of the view to check and edit", () => {
    installReport(fakeApp().app, () => context, () => {});
    expect(toggle().nextElementSibling?.id).toBe("fullscreen");
    expect(form().hidden).toBe(true);

    toggle().click();
    expect(form().hidden).toBe(false);
    expect(toggle().getAttribute("aria-expanded")).toBe("true");
    expect(field("context").value).toContain("Lyon Part-Dieu");

    form().querySelector<HTMLButtonElement>("[data-action=cancel]")!.click();
    expect(form().hidden).toBe(true);
  });

  it("sends the report to the server tool, with the context as edited, then closes", async () => {
    const { app, callServerTool } = fakeApp();
    const done = vi.fn();
    installReport(app, () => context, done);
    toggle().click();
    field("description").value = "  The 8:12 is missing ";
    field("context").value = "view: departures";
    form().requestSubmit();
    await flush();

    expect(callServerTool).toHaveBeenCalledWith({
      name: "report_problem",
      arguments: {
        description: "The 8:12 is missing",
        source: "departures",
        context: "view: departures",
        contact: undefined,
        language: "en",
        host: "Claude 1.2",
      },
    });
    expect(form().hidden).toBe(true);
    expect(field("description").value).toBe("");
    expect(done).toHaveBeenCalledWith("Thank you, your report has been sent.");
  });

  it("keeps the panel open with the error when the report is refused", async () => {
    const { app } = fakeApp({ isError: true, content: [{ type: "text", text: "Too many reports" }] });
    const done = vi.fn();
    installReport(app, () => context, done);
    toggle().click();
    field("description").value = "bug";
    form().requestSubmit();
    await flush();

    expect(form().hidden).toBe(false);
    expect(form().querySelector(".report-message")?.textContent).toBe("The report could not be sent: Too many reports");
    expect(field("description").value).toBe("bug");
    expect(done).not.toHaveBeenCalled();
  });

  it("shows the image of the view, sent unless unchecked", async () => {
    const image = "data:image/jpeg;base64,/9j/4AAQ";
    const { app, callServerTool } = fakeApp();
    installReport(app, () => context, () => {}, () => Promise.resolve(image));
    toggle().click();
    await flush();
    const thumbnail = form().querySelector<HTMLImageElement>(".report-screenshot img")!;
    expect(thumbnail.hidden).toBe(false);
    expect(thumbnail.getAttribute("src")).toBe(image);

    field("description").value = "bug";
    form().requestSubmit();
    await flush();
    expect(callServerTool.mock.calls[0][0].arguments.screenshot).toBe(image);

    toggle().click();
    await flush();
    const attach = form().elements.namedItem("screenshot") as HTMLInputElement;
    expect(attach.checked).toBe(true);
    attach.click();
    field("description").value = "again";
    form().requestSubmit();
    await flush();
    expect(callServerTool.mock.calls[1][0].arguments.screenshot).toBeUndefined();
  });

  it("sends the report without image when the view cannot be drawn", async () => {
    const { app, callServerTool } = fakeApp();
    installReport(app, () => context, () => {}, () => Promise.reject(new Error("tainted canvas")));
    toggle().click();
    await flush();
    expect(form().querySelector<HTMLElement>(".report-screenshot label")!.hidden).toBe(true);
    expect(form().querySelector<HTMLElement>(".report-screenshot p")!.hidden).toBe(true);

    field("description").value = "bug";
    form().requestSubmit();
    await flush();
    expect(callServerTool.mock.calls[0][0].arguments.screenshot).toBeUndefined();
  });
});
