import { afterEach, describe, expect, it } from "vitest";
import { shareLink, siteUrl } from "./share";

describe("share", () => {
  afterEach(() => {
    document.head.innerHTML = "";
  });

  it("links to the page of the view, with the choices made in it, without the position of the user", () => {
    const link = shareLink(
      "https://errance.example.org",
      {
        view: "departures",
        args: {
          stop: "Porchefontaine",
          station: true,
          modes: ["REGIONAL_RAIL", "SUBURBAN"],
          via: "Paris Austerlitz",
          arriveBy: false,
          position: "48.79,2.15",
          pageCursor: "LATER|1",
          language: "de",
          lines: [],
        },
      },
      "fr",
    );

    expect(link).toBe("https://errance.example.org/v/departures?stop=Porchefontaine&station=true&modes=REGIONAL_RAIL%2CSUBURBAN&via=Paris+Austerlitz&lang=fr");
  });

  it("leaves out a place given as coordinates, and keeps a false true by default", () => {
    const link = shareLink("https://errance.example.org", { view: "rentals", args: { place: "48.8, 2.3", withVehicles: false, providers: ["velib"] } }, "en");

    expect(link).toBe("https://errance.example.org/v/rentals?withVehicles=false&providers=velib&lang=en");
  });

  it("reads the public origin of the web app given by the server", () => {
    expect(siteUrl()).toBeUndefined();
    document.head.innerHTML = '<script type="application/json" id="motis-site">{"publicUrl":"https://errance.example.org/"}</script>';
    expect(siteUrl()).toBe("https://errance.example.org");
    document.head.innerHTML = '<script type="application/json" id="motis-site">{"publicUrl":"javascript:alert(1)"}</script>';
    expect(siteUrl()).toBeUndefined();
  });
});
