import { describe, expect, it } from 'vitest';
import { squareToGrid } from './review';

describe('squareToGrid', () => {
  it('draws a8 top-left and h1 bottom-right from White\'s side', () => {
    expect(squareToGrid('a8', 'WHITE')).toEqual({ x: 0, y: 0 });
    expect(squareToGrid('h8', 'WHITE')).toEqual({ x: 7, y: 0 });
    expect(squareToGrid('a1', 'WHITE')).toEqual({ x: 0, y: 7 });
    expect(squareToGrid('h1', 'WHITE')).toEqual({ x: 7, y: 7 });
  });

  it('draws h1 top-left and a8 bottom-right from Black\'s side', () => {
    expect(squareToGrid('h1', 'BLACK')).toEqual({ x: 0, y: 0 });
    expect(squareToGrid('a1', 'BLACK')).toEqual({ x: 7, y: 0 });
    expect(squareToGrid('h8', 'BLACK')).toEqual({ x: 0, y: 7 });
    expect(squareToGrid('a8', 'BLACK')).toEqual({ x: 7, y: 7 });
  });

  it('places central squares correctly', () => {
    expect(squareToGrid('e4', 'WHITE')).toEqual({ x: 4, y: 4 });
    expect(squareToGrid('e4', 'BLACK')).toEqual({ x: 3, y: 3 });
    expect(squareToGrid('d5', 'WHITE')).toEqual({ x: 3, y: 3 });
    expect(squareToGrid('d5', 'BLACK')).toEqual({ x: 4, y: 4 });
  });

  it('mirrors every square through the centre when the board is flipped', () => {
    for (const file of 'abcdefgh') {
      for (let rank = 1; rank <= 8; rank++) {
        const w = squareToGrid(`${file}${rank}`, 'WHITE');
        const b = squareToGrid(`${file}${rank}`, 'BLACK');
        expect(b).toEqual({ x: 7 - w.x, y: 7 - w.y });
      }
    }
  });
});
