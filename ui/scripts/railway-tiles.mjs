// Surveys the tiles of the railways of the IGN in Europe, and prints BLOCKS of src/shared/railwayTiles.ts:
//   node scripts/railway-tiles.mjs
// The IGN stores its tiles by blocks of 16 x 16, all of them there (some empty) or none (404), but a few. To run again when it
// changes its layer (about 5,000 requests, a few minutes).
const URL = "https://data.geopf.fr/wmts?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0&LAYER=TRANSPORTNETWORKS.RAILWAYS&STYLE=normal&FORMAT=image/png&TILEMATRIXSET=PM";
const BLOCK = 16;
// FRENCH_OVERLAY_BOUNDS of src/shared/map.ts, and the zooms of its layer over the vector maps
const [SOUTH, WEST, NORTH, EAST] = [34, -25, 71.6, 45];
const [MIN_ZOOM, MAX_ZOOM] = [6, 11];
const column = (lon, z) => Math.floor(((lon + 180) / 360) * 2 ** z);
const row = (lat, z) => Math.floor(((1 - Math.asinh(Math.tan((lat * Math.PI) / 180)) / Math.PI) / 2) * 2 ** z);

async function exists(z, x, y) {
  for (let attempt = 0; attempt < 5; attempt++) {
    try {
      const response = await fetch(`${URL}&TILEMATRIX=${z}&TILEROW=${y}&TILECOL=${x}`, { headers: { "User-Agent": "motis-mcp-app" } });
      await response.arrayBuffer();
      if (response.ok) return true;
      if (response.status === 404) return false;
    } catch {
      // asked again
    }
    await new Promise((resolve) => setTimeout(resolve, 3000));
  }
  throw new Error(`No answer for the tile ${z}/${x}/${y}`);
}

/** Whether the block [bx]/[by] exists: its corners and its middle are asked, within the extent. */
async function blockExists(z, bx, by) {
  const [x1, x2] = [Math.max(bx * BLOCK, column(WEST, z)), Math.min(bx * BLOCK + BLOCK - 1, column(EAST, z))];
  const [y1, y2] = [Math.max(by * BLOCK, row(NORTH, z)), Math.min(by * BLOCK + BLOCK - 1, row(SOUTH, z))];
  const tiles = [[x1, y1], [x2, y2], [x1, y2], [x2, y1], [(x1 + x2) >> 1, (y1 + y2) >> 1]];
  const found = await Promise.all(tiles.map(([x, y]) => exists(z, x, y)));
  // a missing tile here or there: asked, rather than a railway not drawn
  if (new Set(found).size > 1) console.error(`The block ${bx}/${by} of zoom ${z} is not entire`);
  return found.includes(true);
}

for (let z = MIN_ZOOM; z <= MAX_ZOOM; z++) {
  const [x1, x2, y1, y2] = [column(WEST, z), column(EAST, z), row(NORTH, z), row(SOUTH, z)].map((it) => Math.floor(it / BLOCK));
  const rows = [];
  for (let y = y1; y <= y2; y++) {
    let line = "";
    // one block after the other: 5 requests at a time
    for (let x = x1; x <= x2; x++) line += (await blockExists(z, x, y)) ? "#" : ".";
    rows.push(line);
  }
  console.log(`  ${z}: { x: ${x1}, y: ${y1}, rows: [\n${rows.map((it) => `    "${it}",`).join("\n")}\n  ] },`);
}
