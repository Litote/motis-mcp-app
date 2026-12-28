import { describe, expect, it } from "vitest";
import { railwayTileExists } from "./railwayTiles";

/** Whether the tile of zoom [z] at [lat], [lon] exists. */
function existsAt(z: number, lat: number, lon: number): boolean {
  const n = 2 ** z;
  const y = ((1 - Math.asinh(Math.tan((lat * Math.PI) / 180)) / Math.PI) / 2) * n;
  return railwayTileExists(z, Math.floor(((lon + 180) / 360) * n), Math.floor(y));
}

describe("railwayTileExists", () => {
  it("knows the cities with a railway at all the zooms", () => {
    // Paris, Inverness, Lisbon, Kiruna, Thessaloniki, Ajaccio
    const cities = [[48.8566, 2.3522], [57.4778, -4.2247], [38.7223, -9.1393], [67.8558, 20.2253], [40.6401, 22.9444], [41.9268, 8.7369]];
    for (const [lat, lon] of cities) for (let z = 6; z <= 11; z++) expect(existsAt(z, lat, lon), `${z}/${lat}/${lon}`).toBe(true);
  });

  it("knows the places without any tile", () => {
    // Reykjavik from zoom 9, Nicosia from zoom 10 (empty tiles before), New York
    for (let z = 9; z <= 11; z++) expect(existsAt(z, 64.1466, -21.9426), `${z}`).toBe(false);
    expect([9, 10, 11].map((z) => existsAt(z, 35.1856, 33.3823))).toEqual([true, false, false]);
    expect(existsAt(10, 40.7, -74)).toBe(false);
  });

  it("lets the other zooms be asked", () => {
    expect(existsAt(12, 35.1856, 33.3823)).toBe(true);
  });
});
