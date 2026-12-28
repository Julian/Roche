export type RowMenuAction =
  | {
      kind: 'button';
      id: string;
      label: string;
      dataAction?: string;
      tone?: 'default' | 'accent' | 'danger';
      disabled?: boolean;
      /** Defaults to true; set false when opening a modal that manages trigger focus return itself. */
      restoreFocus?: boolean;
      onSelect: (triggerEl: HTMLElement | null) => void | Promise<void>;
    }
  | {
      kind: 'link';
      id: string;
      label: string;
      href: string;
      external?: boolean;
      dataAction?: string;
      onClick?: (e: MouseEvent) => void;
    }
  | {
      kind: 'divider';
      id: string;
    };

/** Removes leading, trailing, and duplicate consecutive dividers from a menu action list. */
export function normalizeRowMenuActions(items: readonly RowMenuAction[]): RowMenuAction[] {
  const out: RowMenuAction[] = [];
  for (const item of items) {
    if (item.kind === 'divider') {
      if (out.length === 0 || out[out.length - 1]?.kind === 'divider') continue;
    }
    out.push(item);
  }
  while (out.length > 0 && out[out.length - 1]?.kind === 'divider') {
    out.pop();
  }
  return out;
}
