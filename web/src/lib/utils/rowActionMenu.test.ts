import { describe, expect, it } from 'vitest';
import { normalizeRowMenuActions, type RowMenuAction } from './rowActionMenu';

function btn(id: string): RowMenuAction {
  return { kind: 'button', id, label: id, onSelect: () => {} };
}

function div(id: string): RowMenuAction {
  return { kind: 'divider', id };
}

describe('normalizeRowMenuActions', () => {
  it('strips leading, trailing, and consecutive dividers while keeping inner separators', () => {
    expect(
      normalizeRowMenuActions([
        div('d0'),
        btn('a'),
        div('d1'),
        div('d2'),
        btn('b'),
        div('d3'),
      ]),
    ).toEqual([
      expect.objectContaining({ id: 'a' }),
      expect.objectContaining({ id: 'd1', kind: 'divider' }),
      expect.objectContaining({ id: 'b' }),
    ]);
  });

  it('returns empty array when only dividers are supplied', () => {
    expect(normalizeRowMenuActions([div('d1'), div('d2')])).toEqual([]);
    expect(normalizeRowMenuActions([])).toEqual([]);
  });
});
