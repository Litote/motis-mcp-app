/** Side of a block of tiles of the IGN: all its tiles exist (some without any line), or none, but a few. */
const BLOCK = 16;

/**
 * Blocks of tiles of the railways of the IGN in Europe, by zoom: "#" for those which exist, from the block [x]/[y]. The
 * IGN answers a 404 for the others (seas, islands, regions without railway). Printed by scripts/railway-tiles.mjs.
 */
const BLOCKS: Record<number, { x: number; y: number; rows: string[] }> = {
  6: { x: 1, y: 0, rows: [
    ".#",
    "##",
  ] },
  7: { x: 3, y: 1, rows: [
    ".#.",
    "###",
    "##.",
  ] },
  8: { x: 6, y: 3, rows: [
    "..##.",
    ".###.",
    ".####",
    ".###.",
  ] },
  9: { x: 13, y: 6, rows: [
    "........",
    "....##..",
    "...###..",
    "..####..",
    "..#####.",
    "..######",
    "..####..",
  ] },
  10: { x: 27, y: 13, rows: [
    "..............",
    "..............",
    ".......####...",
    ".......####...",
    "......#####...",
    ".....######...",
    "...##.#####...",
    "...#######....",
    "...#######....",
    "....#######...",
    "...########.##",
    "...#######....",
    "...##.........",
  ] },
  11: { x: 55, y: 26, rows: [
    "..........................",
    "..........................",
    "..........................",
    "..........................",
    "...............##.........",
    "..............#.####......",
    ".............#######......",
    ".............#######......",
    "............########......",
    "...........##########.....",
    "..........##########......",
    "...........#####.###......",
    "......###..########.......",
    "......###..####.####......",
    ".....####..########.......",
    ".....#############........",
    ".....#############........",
    ".......###########........",
    ".......#############......",
    "........############......",
    ".....#########.#####...#..",
    ".....######.#######....###",
    ".....#####.########.......",
    ".....#####...##.##........",
    "......##..................",
    "..........................",
  ] },
};

/** False when the IGN has no tile [z]/[x]/[y] of the railways of Europe, true for a zoom which is not known here. */
export function railwayTileExists(z: number, x: number, y: number): boolean {
  const blocks = BLOCKS[z];
  if (!blocks) return true;
  return blocks.rows[Math.floor(y / BLOCK) - blocks.y]?.[Math.floor(x / BLOCK) - blocks.x] === "#";
}
