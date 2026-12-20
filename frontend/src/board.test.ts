import { describe, expect, it } from 'vitest';
import { isLightSquare } from './board';

/** "e4" → [row, col] in the board[row][col] layout (row 0 = rank 1, col 0 = a-file). */
function rc(square: string): [number, number] {
  return [Number(square[1]) - 1, square.charCodeAt(0) - 97];
}

const light = (square: string) => isLightSquare(...rc(square));

describe('isLightSquare', () => {
  it('has a dark a1 and a light h1 ("light on the right")', () => {
    expect(light('a1')).toBe(false);
    expect(light('h1')).toBe(true);
  });

  it('has a light a8 and a dark h8', () => {
    expect(light('a8')).toBe(true);
    expect(light('h8')).toBe(false);
  });

  it('puts each queen on her own colour', () => {
    expect(light('d1')).toBe(true);
    expect(light('d8')).toBe(false);
  });

  it('alternates along every rank and file', () => {
    for (let row = 0; row < 8; row++) {
      for (let col = 0; col < 7; col++) {
        expect(isLightSquare(row, col + 1)).toBe(!isLightSquare(row, col));
        expect(isLightSquare(col + 1, row)).toBe(!isLightSquare(col, row));
      }
    }
  });
});
