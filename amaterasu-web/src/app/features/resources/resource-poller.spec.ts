import { DOCUMENT } from '@angular/common';
import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { POLL_MS, ResourcePoller, resourcePoller } from './resource-poller';

/** A page whose visibility the test sets. */
class FakeDocument extends EventTarget {
  visibilityState: DocumentVisibilityState = 'visible';

  hide(hidden: boolean): void {
    this.visibilityState = hidden ? 'hidden' : 'visible';
    this.dispatchEvent(new Event('visibilitychange'));
  }
}

describe('ResourcePoller', () => {
  let load: jasmine.Spy<() => Promise<unknown>>;
  let doc: FakeDocument;

  beforeEach(() => {
    jasmine.clock().install();
    jasmine.clock().mockDate(new Date('2026-12-11T10:00:00Z'));
    load = jasmine.createSpy('load').and.resolveTo(undefined);
    doc = new FakeDocument();
  });

  afterEach(() => jasmine.clock().uninstall());

  async function settle(): Promise<void> {
    for (let i = 0; i < 5; i++) await Promise.resolve();
  }

  async function advance(ms: number): Promise<void> {
    jasmine.clock().tick(ms);
    await settle();
  }

  it('loads at once, then every 15 s, and says how long ago', async () => {
    const poller = new ResourcePoller(load, signal(true), doc as unknown as Document);
    poller.sync();
    await advance(0);
    expect(load).toHaveBeenCalledTimes(1);
    expect(poller.ago()).toBe('updated 0 s ago');
    await advance(5000);
    expect(poller.ago()).toBe('updated 5 s ago');
    await advance(POLL_MS - 5000);
    expect(load).toHaveBeenCalledTimes(2);
    poller.stop();
  });

  it('runs a refresh asked for during a slow load as soon as that load ends', async () => {
    let finish!: () => void;
    load.and.returnValue(new Promise<void>(resolve => (finish = resolve)));
    const poller = new ResourcePoller(load, signal(true), doc as unknown as Document);
    poller.sync();
    await advance(0);
    expect(load).toHaveBeenCalledTimes(1);
    load.and.resolveTo(undefined);
    poller.refresh();
    expect(load).toHaveBeenCalledTimes(1);
    finish();
    await settle();
    expect(load).toHaveBeenCalledTimes(2);
    await settle();
    expect(poller.loading()).toBeFalse();
    poller.stop();
  });

  it('keeps going after a failed load and shows why', async () => {
    load.and.rejectWith(new Error('down'));
    const poller = new ResourcePoller(load, signal(true), doc as unknown as Document);
    poller.sync();
    await advance(0);
    expect(poller.error()).toBe('Check your connection and try again.');
    await advance(POLL_MS);
    expect(load).toHaveBeenCalledTimes(2);
    poller.stop();
  });

  it('pauses while the page is hidden or the view inactive, and catches up when back', async () => {
    const active = signal(true);
    TestBed.configureTestingModule({ providers: [{ provide: DOCUMENT, useValue: doc }] });
    const poller = TestBed.runInInjectionContext(() => resourcePoller(load, active));
    TestBed.tick();
    await advance(0);
    expect(load).toHaveBeenCalledTimes(1);

    doc.hide(true);
    await advance(POLL_MS * 3);
    expect(load).toHaveBeenCalledTimes(1);
    expect(poller.on).toBeFalse();

    doc.hide(false);
    await advance(0);
    expect(load).toHaveBeenCalledTimes(2);

    active.set(false);
    TestBed.tick();
    await advance(POLL_MS * 2);
    expect(load).toHaveBeenCalledTimes(2);

    // Away longer than 15 s: loads as soon as it is back
    active.set(true);
    TestBed.tick();
    await advance(0);
    expect(load).toHaveBeenCalledTimes(3);
  });

  it('refresh loads now', async () => {
    const poller = new ResourcePoller(load, signal(true), doc as unknown as Document);
    poller.sync();
    await advance(0);
    poller.refresh();
    await settle();
    expect(load).toHaveBeenCalledTimes(2);
    poller.stop();
  });
});
