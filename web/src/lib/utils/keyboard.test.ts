import { describe, expect, it } from 'vitest';
import { isInteractiveEnterTarget, shouldIgnoreGlobalShortcut } from './keyboard';

function fakeTarget(matchedSelectors: readonly string[]): EventTarget {
  return {
    closest(selector: string) {
      const parts = selector.split(',').map((s) => s.trim());
      return parts.some((p) => matchedSelectors.includes(p)) ? ({} as Element) : null;
    },
  } as unknown as EventTarget;
}

describe('keyboard shortcut guards', () => {
  const baseEvent = { metaKey: false, ctrlKey: false, altKey: false, target: fakeTarget([]) };

  it('ignores shortcuts when a modal is open, modifiers are held, or target is editable', () => {
    expect(shouldIgnoreGlobalShortcut(baseEvent, false)).toBe(false);
    expect(shouldIgnoreGlobalShortcut(baseEvent, true)).toBe(true);
    expect(shouldIgnoreGlobalShortcut({ ...baseEvent, metaKey: true }, false)).toBe(true);
    expect(shouldIgnoreGlobalShortcut({ ...baseEvent, ctrlKey: true }, false)).toBe(true);
    expect(shouldIgnoreGlobalShortcut({ ...baseEvent, altKey: true }, false)).toBe(true);
    expect(
      shouldIgnoreGlobalShortcut({ ...baseEvent, target: fakeTarget(['input']) }, false),
    ).toBe(true);
    expect(
      shouldIgnoreGlobalShortcut(
        { ...baseEvent, target: fakeTarget(['[contenteditable]:not([contenteditable="false"])']) },
        false,
      ),
    ).toBe(true);
    expect(
      shouldIgnoreGlobalShortcut({ ...baseEvent, target: fakeTarget(['dialog[open]']) }, false),
    ).toBe(true);
  });

  it('ignores shortcuts when a modal dialog is open via document.querySelector("dialog:modal") unless allowInsideDialog', () => {
    const origDocument = globalThis.document;
    try {
      (globalThis as unknown as { document: Pick<Document, 'querySelector'> }).document = {
        querySelector(selector: string) {
          return selector === 'dialog:modal' ? ({} as Element) : null;
        },
      };
      expect(shouldIgnoreGlobalShortcut(baseEvent, false)).toBe(true);
      expect(shouldIgnoreGlobalShortcut(baseEvent, false, { allowInsideDialog: true })).toBe(false);
      expect(
        shouldIgnoreGlobalShortcut(
          { ...baseEvent, target: fakeTarget(['input']) },
          false,
          { allowInsideDialog: true },
        ),
      ).toBe(true);
    } finally {
      (globalThis as unknown as { document: Document | undefined }).document = origDocument;
    }
  });

  it('allows allowInsideDialog for shortcuts modal toggle while still ignoring editable inputs inside it', () => {
    expect(
      shouldIgnoreGlobalShortcut({ ...baseEvent, target: fakeTarget(['dialog[open]']) }, false, {
        allowInsideDialog: true,
      }),
    ).toBe(false);
    expect(
      shouldIgnoreGlobalShortcut(
        { ...baseEvent, target: fakeTarget(['dialog[open]', 'input']) },
        false,
        { allowInsideDialog: true },
      ),
    ).toBe(true);
  });

  it('detects interactive Enter targets (a, button, summary)', () => {
    expect(isInteractiveEnterTarget(fakeTarget(['a']))).toBe(true);
    expect(isInteractiveEnterTarget(fakeTarget(['button']))).toBe(true);
    expect(isInteractiveEnterTarget(fakeTarget(['summary']))).toBe(true);
    expect(isInteractiveEnterTarget(fakeTarget(['div']))).toBe(false);
    expect(isInteractiveEnterTarget(null)).toBe(false);
  });
});
