/**
 * Whether board[row][col] is a light square. row 0 = rank 1, col 0 = the a-file,
 * so a1 (0,0) is dark and h1 (0,7) is light — "light on the right".
 */
export function isLightSquare(row: number, col: number): boolean {
  return (row + col) % 2 === 1;
}
