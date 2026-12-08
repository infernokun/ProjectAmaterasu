import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { AnnouncementDismissals, AnnouncementList, INFO_SHOWN_MS } from '../../core/announcements';
import { Announcement } from '../../models/announcement.model';
import { ago } from '../format';
import { IconComponent } from './icon.component';
import { MarkdownComponent } from './markdown.component';

/**
 * Staff announcements at the top of a page: the latest one, with "n more" for the rest. Dismissing
 * hides one in this browser. Info ones leave after a day; important ones stay until dismissed.
 */
@Component({
  selector: 'app-announcements-strip',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, MarkdownComponent],
  providers: [AnnouncementList],
  template: `
    @if (visible().length) {
      <section class="strip" aria-label="Announcements">
        @for (item of shown(); track item.id) {
          <article class="item" [class.important]="item.severity === 'IMPORTANT'">
            <span class="ico" aria-hidden="true"><app-icon [name]="item.severity === 'IMPORTANT' ? 'alert' : 'bell'" size="sm" /></span>
            <div class="body">
              <app-markdown class="msg" [source]="item.message" />
              <span class="small muted">{{ item.severity === 'IMPORTANT' ? 'Important · ' : '' }}{{ item.authorUsername }} · {{ when(item.createdAt) }}{{ item.roomId ? '' : ' · to everyone' }}</span>
            </div>
            <div class="acts">
              @if (canDelete(item)) {
                <button type="button" class="act" (click)="list.remove(item)" title="Delete for everyone"
                        aria-label="Delete this announcement for everyone"><app-icon name="trash" size="sm" /></button>
              }
              <button type="button" class="act" (click)="dismissals.dismiss(item.id)" title="Hide it in this browser"
                      aria-label="Dismiss this announcement"><app-icon name="close" size="sm" /></button>
            </div>
          </article>
        }
        @if (visible().length > 1) {
          <button type="button" class="more" [attr.aria-expanded]="expanded()" (click)="expanded.set(!expanded())">
            {{ expanded() ? 'Show less' : visible().length - 1 + ' more' }}</button>
        }
      </section>
    }
  `,
  styles: `
    /* No box of its own, so an empty strip adds no gap to the page */
    :host { display: contents; }
    .strip { display: flex; flex-direction: column; gap: 6px; }
    .item { display: flex; align-items: flex-start; gap: 10px; padding: 8px 8px 8px 12px; border: 1px solid var(--border);
      border-left: 3px solid var(--info); border-radius: 8px; background: var(--surface); }
    .item.important { border-left-color: var(--warn); background: color-mix(in srgb, var(--warn) 7%, var(--surface)); }
    .ico { color: var(--info); padding-top: 2px; flex: none; }
    .important .ico { color: var(--warn); }
    .body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
    .msg { line-height: 1.5; overflow-wrap: anywhere; }
    .acts { display: flex; gap: 2px; flex: none; }
    .act { width: 28px; height: 28px; display: inline-grid; place-items: center; border: 0; border-radius: 6px;
      background: transparent; color: var(--text-3); cursor: pointer; }
    .act:hover { background: var(--surface-2); color: var(--text); }
    .act:focus-visible, .more:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; }
    .more { align-self: flex-start; border: 0; background: none; padding: 2px 4px; color: var(--text-2); font: inherit;
      font-size: 12.5px; font-weight: 600; cursor: pointer; }
    .more:hover { color: var(--text); }
  `,
})
export class AnnouncementsStripComponent {
  protected readonly list = inject(AnnouncementList);
  protected readonly dismissals = inject(AnnouncementDismissals);

  /** The lab whose announcements show, with the site-wide ones; null for the site-wide ones alone. */
  readonly roomId = input<string | null>(null);
  /** Whether the viewer runs this lab, and so may delete its announcements. */
  readonly canManage = input(false);
  /** Admins delete site-wide announcements too. */
  readonly canManageAll = input(false);

  protected readonly expanded = signal(false);
  protected readonly when = ago;

  protected readonly visible = computed(() => {
    const dismissed = this.dismissals.dismissed();
    // Read when the list or dismissals change; an info one past its day goes on the next change or visit
    const now = Date.now();
    return this.list.items().filter(item => !dismissed.has(item.id)
      && (item.severity === 'IMPORTANT' || now - Date.parse(item.createdAt) < INFO_SHOWN_MS));
  });
  protected readonly shown = computed(() => (this.expanded() ? this.visible() : this.visible().slice(0, 1)));

  constructor() {
    effect(() => {
      const roomId = this.roomId();
      untracked(() => this.list.load(roomId));
    });
  }

  protected canDelete(item: Announcement): boolean {
    return this.canManageAll() || (!!item.roomId && this.canManage());
  }
}
