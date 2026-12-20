import { describe, expect, it } from 'vitest';
import { hitTestListDrop, hitTestRankDrop } from './pointerReorder';

describe('pointerReorder hit-testing', () => {
  const rankCards = [
    { id: 'a', top: 100, height: 100 },
    { id: 'b', top: 212, height: 100 },
    { id: 'c', top: 324, height: 100 },
  ];

  it('resolves before, tie, and after zones across rank cards including edges and gaps', () => {
    // Top 27% -> before, middle -> tie, bottom 27% -> after
    expect(hitTestRankDrop(220, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'before' });
    expect(hitTestRankDrop(260, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'tie' });
    expect(hitTestRankDrop(305, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'after' });

    // Hovering over dragged card returns null
    expect(hitTestRankDrop(150, 'a', rankCards)).toBeNull();

    // Pointer above first non-dragged card -> before first
    expect(hitTestRankDrop(50, 'c', rankCards)).toEqual({ targetId: 'a', zone: 'before' });

    // Pointer below last non-dragged card -> after last
    expect(hitTestRankDrop(500, 'a', rankCards)).toEqual({ targetId: 'c', zone: 'after' });

    // Pointer inside gap between b (ends 312) and c (starts 324) snaps cleanly
    expect(hitTestRankDrop(315, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'after' });
    expect(hitTestRankDrop(322, 'a', rankCards)).toEqual({ targetId: 'c', zone: 'before' });
  });

  it('resolves list drop target indices while ignoring self-drops', () => {
    const rows = [
      { idx: 0, top: 0, height: 60 },
      { idx: 1, top: 64, height: 60 },
      { idx: 2, top: 128, height: 60 },
    ];

    expect(hitTestListDrop(30, 0, rows)).toBeNull();
    expect(hitTestListDrop(90, 0, rows)).toBe(1);
    expect(hitTestListDrop(150, 0, rows)).toBe(2);
    expect(hitTestListDrop(-20, 2, rows)).toBe(0);
    expect(hitTestListDrop(300, 0, rows)).toBe(2);
    expect(hitTestListDrop(300, 2, rows)).toBeNull();
  });
});
