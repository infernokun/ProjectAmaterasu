import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../services/auth.service';
import { FakeAuthService } from '../../testing/fake-auth';
import { PreferencesStore } from './preferences.store';

describe('PreferencesStore', () => {
  let auth: FakeAuthService;
  const root = document.documentElement;
  const clear = () => {
    localStorage.removeItem('amaterasu.preferences');
    localStorage.removeItem('amaterasu.preferences.u1');
    root.removeAttribute('data-motion');
  };

  beforeEach(() => {
    clear();
    auth = new FakeAuthService();
    TestBed.configureTestingModule({ providers: [{ provide: AuthService, useValue: auth }] });
  });

  afterEach(clear);

  it('starts with the scenario-then-board default, nothing hidden or folded, motion on', () => {
    const store = TestBed.inject(PreferencesStore);
    TestBed.tick();
    expect(store.labStart()).toBe('auto');
    expect(store.hideSolved()).toBeFalse();
    expect(store.isCollapsed()('labs:failed')).toBeFalse();
    expect(root.hasAttribute('data-motion')).toBeFalse();
  });

  it('remembers folded sections and choices for the device and the user, and applies reduce motion', () => {
    auth.signIn({ id: 'u1' }, 'MEMBER');
    const store = TestBed.inject(PreferencesStore);
    store.toggleCollapsed('labs:failed');
    store.set({ reduceMotion: true, labStart: 'challenges' });
    TestBed.tick();
    expect(store.isCollapsed()('labs:failed')).toBeTrue();
    expect(root.getAttribute('data-motion')).toBe('reduce');
    const saved = JSON.parse(localStorage.getItem('amaterasu.preferences.u1')!);
    expect(saved).toEqual(jasmine.objectContaining({ labStart: 'challenges', reduceMotion: true, collapsed: { 'labs:failed': true } }));
    store.toggleCollapsed('labs:failed');
    expect(store.isCollapsed()('labs:failed')).toBeFalse();
  });

  it('ignores storage it cannot read', () => {
    localStorage.setItem('amaterasu.preferences', '{not json');
    const store = TestBed.inject(PreferencesStore);
    TestBed.tick();
    expect(store.labStart()).toBe('auto');
  });

  it('remembers the Labs categories, cleaned, for the user', () => {
    auth.signIn({ id: 'u1' }, 'MEMBER');
    const store = TestBed.inject(PreferencesStore);
    store.setLabCategories([' Web ', 'web', 'Crypto', '']);
    expect(store.labCategories()).toEqual(['web', 'crypto']);
    expect(JSON.parse(localStorage.getItem('amaterasu.preferences.u1')!).labCategories).toEqual(['web', 'crypto']);
  });

  it('reads back only string categories', () => {
    localStorage.setItem('amaterasu.preferences', JSON.stringify({ labCategories: ['web', 3, null] }));
    const store = TestBed.inject(PreferencesStore);
    expect(store.labCategories()).toEqual(['web']);
  });
});
