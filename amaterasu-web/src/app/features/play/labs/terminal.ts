import { InjectionToken } from '@angular/core';

/** The parts of xterm.js the terminal uses. */
export interface XtermDisposable {
  dispose(): void;
}

export interface Xterm extends XtermDisposable {
  readonly cols: number;
  readonly rows: number;
  open(parent: HTMLElement): void;
  write(data: string | Uint8Array): void;
  writeln(data: string): void;
  focus(): void;
  onData(listener: (data: string) => void): XtermDisposable;
  onResize(listener: (size: { cols: number; rows: number }) => void): XtermDisposable;
  loadAddon(addon: unknown): void;
}

export interface XtermFit {
  fit(): void;
}

export interface XtermKit {
  create(): { terminal: Xterm; fit: XtermFit };
}

/** xterm.js loads with the first terminal, so it stays out of the main bundle; bundled, never from a CDN. */
export const XTERM_LOADER = new InjectionToken<() => Promise<XtermKit>>('XTERM_LOADER', {
  providedIn: 'root',
  factory: () => async () => {
    const [{ Terminal }, { FitAddon }] = await Promise.all([import('@xterm/xterm'), import('@xterm/addon-fit')]);
    return {
      create: () => {
        const terminal = new Terminal({
          cursorBlink: true,
          convertEol: false,
          fontFamily: "'IBM Plex Mono', ui-monospace, monospace",
          fontSize: 13,
          scrollback: 5000,
          theme: { background: '#08090b', foreground: '#c9ced6', cursor: '#f1f3f5' },
        });
        const fit = new FitAddon();
        terminal.loadAddon(fit);
        return { terminal: terminal as unknown as Xterm, fit };
      },
    };
  },
});
