import { Component, signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CategoriesFieldComponent, MAX_CATEGORIES, withCategories } from './categories-field.component';

@Component({
  imports: [CategoriesFieldComponent],
  template: `<app-categories-field [(value)]="value" [suggestions]="suggestions()" />`,
})
class HostComponent {
  readonly value = signal<string[]>(['Web']);
  readonly suggestions = signal(['Blue team', 'Crypto', 'Forensics', 'web']);
}

describe('withCategories', () => {
  it('trims, collapses spaces and drops blanks and repeats ignoring case', () => {
    expect(withCategories(['Web'], ['  Blue   team ', '', 'WEB', 'blue TEAM', 'Crypto'])).toEqual(['Web', 'Blue team', 'Crypto']);
  });

  it('keeps each one to 40 characters and the list to the most a lab can have', () => {
    expect(withCategories([], ['x'.repeat(50)])).toEqual(['x'.repeat(40)]);
    const many = Array.from({ length: 12 }, (_, i) => `c${i}`);
    expect(withCategories([], many).length).toBe(MAX_CATEGORIES);
  });
});

describe('CategoriesFieldComponent', () => {
  let fixture: ComponentFixture<HostComponent>;
  const el = () => fixture.nativeElement as HTMLElement;
  const box = () => el().querySelector<HTMLInputElement>('input[role="combobox"]')!;
  const chips = () => [...el().querySelectorAll('.chips li')].map(li => li.textContent!.trim());
  const options = () => [...el().querySelectorAll('[role="option"]')].map(o => o.textContent!.trim());
  const type = (text: string) => {
    box().value = text;
    box().dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };
  const key = (name: string) => {
    box().dispatchEvent(new KeyboardEvent('keydown', { key: name, cancelable: true }));
    fixture.detectChanges();
  };

  beforeEach(() => {
    fixture = TestBed.createComponent(HostComponent);
    fixture.detectChanges();
  });

  it('is labelled, and offers the categories other labs use that this one does not have yet', () => {
    expect(el().querySelector<HTMLLabelElement>('label')!.htmlFor).toBe(box().id);
    expect(chips()).toEqual(['Web']);
    expect(box().getAttribute('aria-expanded')).toBe('false');
    box().dispatchEvent(new Event('focus'));
    fixture.detectChanges();
    expect(box().getAttribute('aria-expanded')).toBe('true');
    expect(options()).toEqual(['Blue team', 'Crypto', 'Forensics']);
    type('or');
    expect(options()).toEqual(['Forensics']);
  });

  it('adds typed text with Enter or a comma, and a suggestion picked with the arrows', () => {
    box().dispatchEvent(new Event('focus'));
    type('Red team');
    key('Enter');
    expect(fixture.componentInstance.value()).toEqual(['Web', 'Red team']);
    expect(box().value).toBe('');

    type('OSINT, Cloud,');
    expect(fixture.componentInstance.value()).toEqual(['Web', 'Red team', 'OSINT', 'Cloud']);

    type('cr');
    expect(options()).toEqual(['Crypto']);
    key('ArrowDown');
    expect(box().getAttribute('aria-activedescendant')).toBe(el().querySelector('[role="option"]')!.id);
    key('Enter');
    expect(fixture.componentInstance.value()).toEqual(['Web', 'Red team', 'OSINT', 'Cloud', 'Crypto']);
  });

  it('adds a suggestion on click and removes a chip with its button', () => {
    box().dispatchEvent(new Event('focus'));
    fixture.detectChanges();
    el().querySelectorAll<HTMLElement>('[role="option"]')[0].click();
    fixture.detectChanges();
    expect(chips()).toEqual(['Web', 'Blue team']);
    el().querySelector<HTMLButtonElement>('[aria-label="Remove Web"]')!.click();
    fixture.detectChanges();
    expect(fixture.componentInstance.value()).toEqual(['Blue team']);
  });

  it('hides the list with Escape and stops offering once the lab has the most it can', () => {
    box().dispatchEvent(new Event('focus'));
    fixture.detectChanges();
    key('Escape');
    expect(box().getAttribute('aria-expanded')).toBe('false');

    fixture.componentInstance.value.set(Array.from({ length: MAX_CATEGORIES }, (_, i) => `c${i}`));
    fixture.detectChanges();
    type('more');
    key('Enter');
    expect(fixture.componentInstance.value().length).toBe(MAX_CATEGORIES);
    expect(options()).toEqual([]);
    expect(el().querySelector('.help')!.textContent).toContain('Remove one to add another');
  });
});
