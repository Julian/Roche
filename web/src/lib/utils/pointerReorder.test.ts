import { afterEach, describe, expect, it, vi } from 'vitest';
import { hitTestListDrop, hitTestRankDrop, startPointerReorder } from './pointerReorder';

describe('pointerReorder hit-testing', () => {
  const rankCards = [
    { id: 'a', left: 20, width: 600, top: 100, height: 100 },
    { id: 'b', left: 20, width: 600, top: 212, height: 100 },
    { id: 'c', left: 20, width: 600, top: 324, height: 100 },
  ];

  it('resolves before, tie, and after zones across stacked rank cards including edges and gaps', () => {
    expect(hitTestRankDrop(100, 220, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'before' });
    expect(hitTestRankDrop(100, 260, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'tie' });
    expect(hitTestRankDrop(100, 305, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'after' });

    // Hovering over dragged card returns null
    expect(hitTestRankDrop(100, 150, 'a', rankCards)).toBeNull();

    // Pointer above first non-dragged card -> before first
    expect(hitTestRankDrop(100, 50, 'c', rankCards)).toEqual({ targetId: 'a', zone: 'before' });

    // Pointer below last non-dragged card -> after last
    expect(hitTestRankDrop(100, 500, 'a', rankCards)).toEqual({ targetId: 'c', zone: 'after' });

    // Pointer inside vertical gap between b (ends 312) and c (starts 324) snaps cleanly
    expect(hitTestRankDrop(100, 315, 'a', rankCards)).toEqual({ targetId: 'b', zone: 'after' });
    expect(hitTestRankDrop(100, 322, 'a', rankCards)).toEqual({ targetId: 'c', zone: 'before' });
  });

  it('uses 2D hit-testing to distinguish side-by-side tied cards sharing identical top/height', () => {
    const tiedLayout = [
      { id: 'a', left: 20, width: 280, top: 100, height: 100 },
      { id: 'b', left: 320, width: 280, top: 100, height: 100 },
      { id: 'c', left: 20, width: 580, top: 212, height: 100 },
    ];

    // Dragging A horizontally onto tied sibling B resolves B (not null)
    expect(hitTestRankDrop(420, 115, 'a', tiedLayout)).toEqual({ targetId: 'b', zone: 'before' });
    expect(hitTestRankDrop(420, 150, 'a', tiedLayout)).toEqual({ targetId: 'b', zone: 'tie' });
    expect(hitTestRankDrop(420, 190, 'a', tiedLayout)).toEqual({ targetId: 'b', zone: 'after' });

    // Dragging B slightly within itself returns null (not A)
    expect(hitTestRankDrop(400, 150, 'b', tiedLayout)).toBeNull();

    // Dragging B left onto A resolves A
    expect(hitTestRankDrop(120, 150, 'b', tiedLayout)).toEqual({ targetId: 'a', zone: 'tie' });

    // Dragging C up onto the right-hand tied card B resolves B, and onto left-hand A resolves A
    expect(hitTestRankDrop(450, 150, 'c', tiedLayout)).toEqual({ targetId: 'b', zone: 'tie' });
    expect(hitTestRankDrop(100, 150, 'c', tiedLayout)).toEqual({ targetId: 'a', zone: 'tie' });

    // Horizontal gap between A (right=300) and B (left=320) snaps to nearest sibling
    expect(hitTestRankDrop(315, 150, 'a', tiedLayout)).toEqual({ targetId: 'b', zone: 'tie' });
    expect(hitTestRankDrop(304, 150, 'a', tiedLayout)).toBeNull();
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

describe('startPointerReorder lifecycle', () => {
  const originalWindow = globalThis.window;
  const originalDocument = globalThis.document;

  afterEach(() => {
    Object.defineProperty(globalThis, 'window', {
      value: originalWindow,
      configurable: true,
      writable: true,
    });
    Object.defineProperty(globalThis, 'document', {
      value: originalDocument,
      configurable: true,
      writable: true,
    });
  });

  function installFakeDom() {
    const listeners = new Map<
      string,
      Array<{ fn: (...args: unknown[]) => void; capture: boolean }>
    >();
    const fakeWindow = {
      addEventListener: vi.fn(
        (
          type: string,
          fn: (...args: unknown[]) => void,
          opts?: boolean | AddEventListenerOptions,
        ) => {
          const capture = typeof opts === 'boolean' ? opts : Boolean(opts?.capture);
          const list = listeners.get(type) ?? [];
          list.push({ fn, capture });
          listeners.set(type, list);
        },
      ),
      removeEventListener: vi.fn(
        (type: string, fn: (...args: unknown[]) => void, opts?: boolean | EventListenerOptions) => {
          const capture = typeof opts === 'boolean' ? opts : Boolean(opts?.capture);
          const list = listeners.get(type) ?? [];
          listeners.set(
            type,
            list.filter((entry) => entry.fn !== fn || entry.capture !== capture),
          );
        },
      ),
    };
    const fakeDocument = {
      body: { style: { userSelect: '' } },
    };
    Object.defineProperty(globalThis, 'window', {
      value: fakeWindow,
      configurable: true,
      writable: true,
    });
    Object.defineProperty(globalThis, 'document', {
      value: fakeDocument,
      configurable: true,
      writable: true,
    });

    const emit = (type: string, event: Record<string, unknown>) => {
      for (const entry of Array.from(listeners.get(type) ?? [])) {
        entry.fn(event);
      }
    };

    return { fakeWindow, fakeDocument, listeners, emit };
  }

  function fakeTarget(matchedSelectors: readonly string[]): Element {
    return {
      closest(selector: string) {
        const parts = selector.split(',').map((s) => s.trim());
        return parts.some((p) => matchedSelectors.includes(p)) ? ({} as Element) : null;
      },
    } as unknown as Element;
  }

  it('enforces drag threshold, handle-only touch, interactive skip, and commits on pointerup', () => {
    const dom = installFakeDom();
    const onStart = vi.fn();
    const onMove = vi.fn();
    const onCommit = vi.fn();
    const onCancel = vi.fn();

    // Touch outside handle does not start
    expect(
      startPointerReorder(
        {
          isPrimary: true,
          pointerType: 'touch',
          button: 0,
          pointerId: 1,
          clientX: 10,
          clientY: 10,
          target: fakeTarget([]),
          currentTarget: null,
          cancelable: true,
          preventDefault: vi.fn(),
        } as unknown as PointerEvent,
        { handleSelector: '.grip', onStart, onMove, onCommit, onCancel },
      ),
    ).toBeNull();

    // Mouse on interactive button outside handle does not start
    expect(
      startPointerReorder(
        {
          isPrimary: true,
          pointerType: 'mouse',
          button: 0,
          pointerId: 2,
          clientX: 10,
          clientY: 10,
          target: fakeTarget(['button']),
          currentTarget: null,
          cancelable: true,
          preventDefault: vi.fn(),
        } as unknown as PointerEvent,
        { handleSelector: '.grip', onStart, onMove, onCommit, onCancel },
      ),
    ).toBeNull();

    // Mouse drag on card body activates after 4px threshold and commits on pointerup
    const abort = startPointerReorder(
      {
        isPrimary: true,
        pointerType: 'mouse',
        button: 0,
        pointerId: 3,
        clientX: 100,
        clientY: 100,
        target: fakeTarget([]),
        currentTarget: null,
        cancelable: true,
        preventDefault: vi.fn(),
      } as unknown as PointerEvent,
      { handleSelector: '.grip', onStart, onMove, onCommit, onCancel },
    );
    expect(abort).not.toBeNull();

    // Sub-threshold move does not activate
    dom.emit('pointermove', {
      pointerId: 3,
      clientX: 102,
      clientY: 101,
      cancelable: true,
      preventDefault: vi.fn(),
    });
    expect(onStart).not.toHaveBeenCalled();

    // Exceeds threshold -> activates and disables userSelect
    dom.emit('pointermove', {
      pointerId: 3,
      clientX: 100,
      clientY: 110,
      cancelable: true,
      preventDefault: vi.fn(),
    });
    expect(onStart).toHaveBeenCalledTimes(1);
    expect(onMove).toHaveBeenLastCalledWith(100, 110);
    expect(dom.fakeDocument.body.style.userSelect).toBe('none');

    // Release commits and restores userSelect + removes listeners
    dom.emit('pointerup', { pointerId: 3 });
    expect(onCommit).toHaveBeenCalledTimes(1);
    expect(onCancel).not.toHaveBeenCalled();
    expect(dom.fakeDocument.body.style.userSelect).toBe('');
    expect(dom.listeners.get('pointermove')).toEqual([]);
  });

  it('cancels active drag cleanly on Escape (capture + stopPropagation) and window blur', () => {
    const dom = installFakeDom();
    const onStart = vi.fn();
    const onMove = vi.fn();
    const onCommit = vi.fn();
    const onCancel = vi.fn();

    // Escape cancels with preventDefault + stopPropagation
    startPointerReorder(
      {
        isPrimary: true,
        pointerType: 'touch',
        button: 0,
        pointerId: 10,
        clientX: 50,
        clientY: 50,
        target: fakeTarget(['.grip']),
        currentTarget: null,
        cancelable: true,
        preventDefault: vi.fn(),
      } as unknown as PointerEvent,
      { handleSelector: '.grip', onStart, onMove, onCommit, onCancel },
    );
    expect(dom.listeners.get('keydown')?.[0]?.capture).toBe(true);
    dom.emit('pointermove', {
      pointerId: 10,
      clientX: 50,
      clientY: 60,
      cancelable: true,
      preventDefault: vi.fn(),
    });
    const escPrevent = vi.fn();
    const escStop = vi.fn();
    dom.emit('keydown', { key: 'Escape', preventDefault: escPrevent, stopPropagation: escStop });
    expect(escPrevent).toHaveBeenCalledTimes(1);
    expect(escStop).toHaveBeenCalledTimes(1);
    expect(onCancel).toHaveBeenCalledTimes(1);
    expect(onCommit).not.toHaveBeenCalled();
    expect(dom.fakeDocument.body.style.userSelect).toBe('');

    // Window blur cancels active drag and restores userSelect
    startPointerReorder(
      {
        isPrimary: true,
        pointerType: 'mouse',
        button: 0,
        pointerId: 11,
        clientX: 50,
        clientY: 50,
        target: fakeTarget(['.grip']),
        currentTarget: null,
        cancelable: true,
        preventDefault: vi.fn(),
      } as unknown as PointerEvent,
      { handleSelector: '.grip', onStart, onMove, onCommit, onCancel },
    );
    dom.emit('pointermove', {
      pointerId: 11,
      clientX: 50,
      clientY: 70,
      cancelable: true,
      preventDefault: vi.fn(),
    });
    expect(dom.fakeDocument.body.style.userSelect).toBe('none');
    dom.emit('blur', {});
    expect(onCancel).toHaveBeenCalledTimes(2);
    expect(dom.fakeDocument.body.style.userSelect).toBe('');
    expect(dom.listeners.get('blur')).toEqual([]);
  });
});
