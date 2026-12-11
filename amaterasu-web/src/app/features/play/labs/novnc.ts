import { InjectionToken } from '@angular/core';

/** The parts of noVNC's RFB client the console uses. */
export interface RfbClient extends EventTarget {
  scaleViewport: boolean;
  resizeSession: boolean;
  focusOnClick: boolean;
  background: string;
  disconnect(): void;
  sendCtrlAltDel(): void;
  /** Presses and releases a key, or only one of them when `down` is given. */
  sendKey(keysym: number, code: string | null, down?: boolean): void;
  focus(options?: FocusOptions): void;
}

export interface RfbOptions {
  credentials?: { password?: string };
  shared?: boolean;
  wsProtocols?: string[];
}

export type RfbConstructor = new (target: HTMLElement, channel: WebSocket | string, options?: RfbOptions) => RfbClient;

// noVNC is an ES module with top level await, served as is from /assets/novnc (see angular.json),
// so it loads only when a console opens and stays outside the bundle
const NOVNC_MODULE = 'assets/novnc/core/rfb.js';

export const RFB_LOADER = new InjectionToken<() => Promise<RfbConstructor>>('RFB_LOADER', {
  providedIn: 'root',
  factory: () => async () => {
    const url = new URL(NOVNC_MODULE, document.baseURI).href;
    const module = await import(/* @vite-ignore */ url);
    return module.default as RfbConstructor;
  },
});

const SHIFT = 0xffe1;
// Shifted on a US layout; letters are told by case
const SHIFTED = new Set('~!@#$%^&*()_+{}|:"<>?');

/** The X11 keysym for a typed character. */
export function keysymFor(char: string): number {
  if (char === '\n') return 0xff0d;
  if (char === '\t') return 0xff09;
  const code = char.codePointAt(0)!;
  return (code >= 0x20 && code <= 0x7e) || (code >= 0xa0 && code <= 0xff) ? code : 0x01000000 | code;
}

/** Types text into the VM as keystrokes: VM consoles share no clipboard with the browser. */
export function typeText(rfb: Pick<RfbClient, 'sendKey'>, text: string): void {
  for (const char of text.replace(/\r\n?/g, '\n')) {
    const shift = SHIFTED.has(char) || char !== char.toLowerCase();
    if (shift) rfb.sendKey(SHIFT, 'ShiftLeft', true);
    rfb.sendKey(keysymFor(char), null);
    if (shift) rfb.sendKey(SHIFT, 'ShiftLeft', false);
  }
}
