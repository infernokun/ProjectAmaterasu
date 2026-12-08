import { ChangeDetectionStrategy, Component, ElementRef, computed, input, model, signal, viewChild } from '@angular/core';

const INDENT = '    ';

/**
 * A plain code box: monospace, line numbers, Tab indents and Shift+Tab outdents, Enter keeps the indent.
 * Escape then Tab leaves the box, so the keyboard is never trapped.
 */
@Component({
  selector: 'app-code-editor',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="editor" [class.readonly]="readonly()" [style.--rows]="rows()">
      <div class="gutter" aria-hidden="true">
        <div class="lines" [style.transform]="'translateY(' + -scrollTop() + 'px)'">
          @for (line of lineNumbers(); track line) {<span>{{ line }}</span>}
        </div>
      </div>
      <textarea #area class="code" [id]="inputId()" [value]="value()" [readOnly]="readonly()" wrap="off" spellcheck="false"
                autocapitalize="off" autocomplete="off" [attr.aria-label]="label()" [attr.aria-describedby]="describedBy()"
                (input)="value.set(area.value)" (keydown)="onKey($event)" (scroll)="scrollTop.set(area.scrollTop)"></textarea>
    </div>
  `,
  styles: `
    :host { display: block; }
    .editor { display: grid; grid-template-columns: auto minmax(0, 1fr); border: 1px solid var(--border); border-radius: var(--radius);
      background: var(--surface-2); font-family: var(--font-mono); font-size: 13px; line-height: 20px; overflow: hidden; }
    .editor:focus-within { border-color: var(--accent); }
    .gutter { overflow: hidden; padding: 8px 0; min-width: 40px; border-right: 1px solid var(--border); color: var(--text-3);
      text-align: right; user-select: none; }
    .lines { display: flex; flex-direction: column; padding: 0 8px 0 10px; }
    .code { display: block; width: 100%; min-height: calc(var(--rows) * 20px + 16px); padding: 8px 10px; margin: 0; border: 0;
      resize: vertical; background: transparent; color: var(--text); font: inherit; line-height: inherit; tab-size: 4;
      white-space: pre; overflow: auto; outline: none; }
    .readonly .code { color: var(--text-2); }
  `,
})
export class CodeEditorComponent {
  readonly value = model('');
  readonly readonly = input(false);
  readonly label = input('Code');
  readonly inputId = input<string | null>(null);
  readonly describedBy = input<string | null>(null);
  /** Visible lines before it scrolls. */
  readonly rows = input(14);

  private readonly area = viewChild.required<ElementRef<HTMLTextAreaElement>>('area');
  protected readonly scrollTop = signal(0);
  protected readonly lineNumbers = computed(() => Array.from({ length: this.value().split('\n').length }, (_, i) => i + 1));
  private tabLeaves = false;

  protected onKey(event: KeyboardEvent): void {
    if (this.readonly()) return;
    if (event.key === 'Escape') {
      // The next Tab moves focus on; the dialog stays open
      if (!this.tabLeaves) event.stopPropagation();
      this.tabLeaves = true;
      return;
    }
    if (event.key === 'Tab' && !this.tabLeaves && !event.ctrlKey && !event.altKey && !event.metaKey) {
      event.preventDefault();
      if (event.shiftKey) this.outdent();
      else this.indent();
      return;
    }
    this.tabLeaves = false;
    if (event.key === 'Enter' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.isComposing) {
      event.preventDefault();
      this.newline();
    }
  }

  private indent(): void {
    const area = this.area().nativeElement;
    const { selectionStart: start, selectionEnd: end, value } = area;
    if (!value.slice(start, end).includes('\n')) {
      this.replace(start, end, INDENT, start + INDENT.length, start + INDENT.length);
      return;
    }
    const from = value.lastIndexOf('\n', start - 1) + 1;
    const block = value.slice(from, end);
    const indented = block.replace(/^/gm, INDENT);
    this.replace(from, end, indented, start + INDENT.length, end + indented.length - block.length);
  }

  private outdent(): void {
    const area = this.area().nativeElement;
    const { selectionStart: start, selectionEnd: end, value } = area;
    const from = value.lastIndexOf('\n', start - 1) + 1;
    const block = value.slice(from, end);
    const first = block.match(/^ {1,4}|^\t/)?.[0].length ?? 0;
    const outdented = block.replace(/^( {1,4}|\t)/gm, '');
    if (outdented === block) return;
    this.replace(from, end, outdented, Math.max(from, start - first), end - (block.length - outdented.length));
  }

  private newline(): void {
    const area = this.area().nativeElement;
    const { selectionStart: start, selectionEnd: end, value } = area;
    const lineStart = value.lastIndexOf('\n', start - 1) + 1;
    const line = value.slice(lineStart, start);
    let indent = line.match(/^[ \t]*/)?.[0] ?? '';
    if (/:\s*$/.test(line)) indent += INDENT;
    const text = '\n' + indent;
    this.replace(start, end, text, start + text.length, start + text.length);
  }

  private replace(from: number, to: number, text: string, caretStart: number, caretEnd: number): void {
    const area = this.area().nativeElement;
    area.setRangeText(text, from, to);
    area.setSelectionRange(caretStart, caretEnd);
    this.value.set(area.value);
  }
}
