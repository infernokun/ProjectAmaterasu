import { Component, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { CodeEditorComponent } from './code-editor.component';

@Component({
  imports: [CodeEditorComponent],
  template: `<app-code-editor [(value)]="code" />`,
})
class HostComponent {
  readonly code = signal('');
}

describe('CodeEditorComponent', () => {
  let host: HostComponent;
  let area: HTMLTextAreaElement;
  let fixture: ReturnType<typeof TestBed.createComponent<HostComponent>>;

  function key(key: string, init: KeyboardEventInit = {}): KeyboardEvent {
    const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init });
    area.dispatchEvent(event);
    fixture.detectChanges();
    return event;
  }

  function set(text: string, start = text.length, end = start): void {
    host.code.set(text);
    fixture.detectChanges();
    area.setSelectionRange(start, end);
  }

  beforeEach(() => {
    fixture = TestBed.createComponent(HostComponent);
    host = fixture.componentInstance;
    fixture.detectChanges();
    area = fixture.nativeElement.querySelector('textarea');
  });

  it('numbers every line', () => {
    set('a\nb\nc');
    const numbers = [...fixture.nativeElement.querySelectorAll('.lines span')].map((span: Element) => span.textContent);
    expect(numbers).toEqual(['1', '2', '3']);
  });

  it('indents with Tab and outdents with Shift+Tab', () => {
    set('x = 1', 0);
    expect(key('Tab').defaultPrevented).toBeTrue();
    expect(host.code()).toBe('    x = 1');
    key('Tab', { shiftKey: true });
    expect(host.code()).toBe('x = 1');
  });

  it('indents every selected line', () => {
    set('a\nb', 0, 3);
    key('Tab');
    expect(host.code()).toBe('    a\n    b');
  });

  it('keeps the indent on Enter and adds one after a colon', () => {
    set('def f():');
    key('Enter');
    expect(host.code()).toBe('def f():\n    ');
    key('Enter');
    expect(host.code()).toBe('def f():\n    \n    ');
  });

  it('lets Tab leave after Escape', () => {
    set('x', 1);
    const escape = key('Escape');
    expect(escape.defaultPrevented).toBeFalse();
    expect(key('Tab').defaultPrevented).toBeFalse();
    expect(host.code()).toBe('x');
    expect(key('Tab').defaultPrevented).toBeTrue();
  });
});
