/** Shared layout for the server setup guides. */
export const GUIDE_STYLES = `
  :host { display: block; }
  .steps { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 16px; counter-reset: step; }
  .steps > li { counter-increment: step; }
  .step-h { display: flex; align-items: center; gap: 10px; }
  .step-h::before { content: counter(step); display: inline-grid; place-items: center; width: 26px; height: 26px; flex: none;
    border-radius: 50%; background: var(--accent-soft); color: var(--accent); font-size: 13px; font-weight: 600; }
  .prose { color: var(--text-2); margin: 0; line-height: 1.6; }
  .prose code, li code, td code, dd code { font-family: "IBM Plex Mono", ui-monospace, monospace; font-size: 12.5px; }
  ul.points { margin: 0; padding-left: 20px; color: var(--text-2); line-height: 1.6; }
  dl.trouble { margin: 0; display: grid; gap: 12px; }
  dl.trouble dt { font-weight: 600; }
  dl.trouble dd { margin: 4px 0 0; color: var(--text-2); line-height: 1.6; }
`;
