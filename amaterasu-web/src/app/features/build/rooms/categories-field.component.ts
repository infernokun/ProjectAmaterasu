import { ChangeDetectionStrategy, Component, computed, input, model, signal } from '@angular/core';
import { IconComponent } from '../../../shared/ui/icon.component';

let nextId = 0;

export const MAX_CATEGORIES = 8;
export const MAX_CATEGORY_LENGTH = 40;

const key = (text: string) => text.trim().toLowerCase();

/** The list with these added: trimmed, inner spaces collapsed, no blanks or repeats ignoring case, at most MAX_CATEGORIES. */
export function withCategories(current: string[], added: string[]): string[] {
  const next = [...current];
  for (const raw of added) {
    const text = raw.replace(/\s+/g, ' ').trim().slice(0, MAX_CATEGORY_LENGTH);
    if (text && next.length < MAX_CATEGORIES && !next.some(other => key(other) === key(text))) next.push(text);
  }
  return next;
}

/** A lab's categories as removable chips, added by typing or from the ones other labs use. */
@Component({
  selector: 'app-categories-field',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <div class="field">
      <label class="label" [for]="inputId">Categories</label>
      @if (value().length) {
        <ul class="chips" role="list" aria-label="Categories on this lab">
          @for (category of value(); track category) {
            <li class="tag chip-item">{{ category }}
              <button type="button" class="tag-x" [attr.aria-label]="'Remove ' + category" (click)="remove(category)">
                <app-icon name="close" size="sm" /></button></li>
          }
        </ul>
      }
      <div class="combo">
        <input class="input" [id]="inputId" role="combobox" aria-autocomplete="list" autocomplete="off" spellcheck="false"
               [attr.aria-expanded]="open()" [attr.aria-controls]="open() ? listId : null" [attr.aria-activedescendant]="activeId()"
               [attr.aria-describedby]="helpId" [attr.maxlength]="maxLength" [placeholder]="full() ? '' : 'Add a category'"
               [value]="text()" (input)="onInput($event)" (keydown)="onKey($event)" (focus)="focus()" (blur)="focused.set(false)">
        @if (open()) {
          <ul class="options" role="listbox" [id]="listId" aria-label="Categories other labs use">
            @for (option of matches(); track option; let i = $index) {
              <li role="option" [id]="listId + '-' + i" [class.on]="i === active()" [attr.aria-selected]="i === active()"
                  (mousedown)="$event.preventDefault()" (mousemove)="active.set(i)" (click)="add([option])">{{ option }}</li>
            }
          </ul>
        }
      </div>
      <span class="help" [id]="helpId">{{ full()
        ? 'That is the most a lab can have. Remove one to add another.'
        : 'Players filter the Labs list by these. Press Enter or comma to add; pick one other labs use or type your own. Up to ' + maxCount + '.' }}</span>
    </div>
  `,
  styles: `
    :host { display: block; }
    .chips { display: flex; flex-wrap: wrap; gap: 6px; margin: 0; padding: 0; list-style: none; }
    .chip-item { padding-right: 2px; height: auto; min-height: 22px; white-space: normal; overflow-wrap: anywhere; }
    .tag-x { display: inline-grid; place-items: center; width: 20px; height: 20px; border: 0; border-radius: 4px; background: transparent;
      color: var(--text-3); cursor: pointer; padding: 0; flex: none; }
    .tag-x:hover { color: var(--text); background: var(--surface-2); }
    .tag-x:focus-visible { outline: 2px solid var(--focus); outline-offset: 1px; }
    .combo { position: relative; max-width: 420px; }
    .options { position: absolute; z-index: 5; top: calc(100% + 4px); left: 0; right: 0; max-height: 240px; overflow: auto; margin: 0;
      padding: 4px; list-style: none; background: var(--surface); border: 1px solid var(--border-2); border-radius: 8px; box-shadow: var(--shadow); }
    .options li { padding: 8px 10px; border-radius: 6px; cursor: pointer; color: var(--text); overflow-wrap: anywhere; }
    .options li.on { background: var(--accent-soft); }
  `,
})
export class CategoriesFieldComponent {
  readonly value = model<string[]>([]);
  /** Categories in use elsewhere, offered as the author types. */
  readonly suggestions = input<string[]>([]);

  protected readonly maxCount = MAX_CATEGORIES;
  protected readonly maxLength = MAX_CATEGORY_LENGTH;
  protected readonly inputId = `cat-input-${++nextId}`;
  protected readonly listId = `cat-list-${nextId}`;
  protected readonly helpId = `cat-help-${nextId}`;

  protected readonly text = signal('');
  protected readonly focused = signal(false);
  /** Escape hides the list until the next keystroke. */
  protected readonly dismissed = signal(false);
  protected readonly active = signal(-1);

  protected readonly full = computed(() => this.value().length >= MAX_CATEGORIES);
  protected readonly matches = computed(() => {
    const taken = new Set(this.value().map(key));
    const typed = key(this.text());
    return this.suggestions().filter(option => !taken.has(key(option)) && (!typed || key(option).includes(typed))).slice(0, 8);
  });
  protected readonly open = computed(() => this.focused() && !this.dismissed() && !this.full() && this.matches().length > 0);
  protected readonly activeId = computed(() => (this.open() && this.active() >= 0 ? `${this.listId}-${this.active()}` : null));

  protected focus(): void {
    this.focused.set(true);
    this.dismissed.set(false);
  }

  protected onInput(event: Event): void {
    const input = event.target as HTMLInputElement;
    const parts = input.value.split(',');
    if (parts.length > 1) {
      // Typed or pasted commas add everything before the last one
      this.add(parts.slice(0, -1));
      input.value = parts[parts.length - 1];
    }
    this.text.set(input.value);
    this.dismissed.set(false);
    this.active.set(-1);
  }

  protected onKey(event: KeyboardEvent): void {
    const count = this.matches().length;
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowUp':
        if (!count || this.full()) return;
        event.preventDefault();
        this.dismissed.set(false);
        this.active.set(event.key === 'ArrowDown' ? (this.active() + 1) % count : (this.active() <= 0 ? count : this.active()) - 1);
        return;
      case 'Enter': {
        const picked = this.open() && this.active() >= 0 ? this.matches()[this.active()] : this.text();
        if (!picked.trim()) return;
        event.preventDefault();
        this.add([picked]);
        return;
      }
      case 'Escape':
        if (this.open()) {
          event.preventDefault();
          event.stopPropagation();
          this.dismissed.set(true);
          this.active.set(-1);
        }
        return;
      case 'Backspace':
        if (!this.text() && this.value().length) this.value.set(this.value().slice(0, -1));
        return;
    }
  }

  protected add(texts: string[]): void {
    this.value.set(withCategories(this.value(), texts));
    this.text.set('');
    this.active.set(-1);
  }

  protected remove(category: string): void {
    this.value.set(this.value().filter(other => other !== category));
  }
}
