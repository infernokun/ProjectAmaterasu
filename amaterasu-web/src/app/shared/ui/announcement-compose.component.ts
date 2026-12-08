import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { AnnouncementList, plainText } from '../../core/announcements';
import { AnnouncementsService } from '../../core/services/announcements.service';
import { Announcement, AnnouncementSeverity } from '../../models/announcement.model';
import { ago } from '../format';
import { ToastService } from '../services/toast.service';
import { IconComponent } from './icon.component';

type Scope = 'lab' | 'everyone';

const MAX = 2000;
const RECENT = 3;

/** Where staff write an announcement: to one lab, or for admins to everyone. Lists the latest few to delete. */
@Component({
  selector: 'app-announcement-compose',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  providers: [AnnouncementList],
  template: `
    <form class="card stack tight compose" aria-label="Post an announcement" (submit)="$event.preventDefault(); post()">
      <label class="visually-hidden" for="announce-text">Announcement</label>
      <textarea id="announce-text" class="input" rows="2" [attr.maxlength]="max" [value]="text()"
                [placeholder]="scope() === 'everyone' ? 'Announce to everyone signed in (Markdown)' : 'Announce to everyone in ' + (roomName() || 'this lab') + ' (Markdown)'"
                (input)="text.set($any($event.target).value)" (keydown.control.enter)="post()" (keydown.meta.enter)="post()"></textarea>
      <div class="row controls">
        @if (scopes().length > 1) {
          <div class="seg" role="group" aria-label="Send to">
            @for (option of scopes(); track option.value) {
              <button type="button" [class.on]="scope() === option.value" [attr.aria-pressed]="scope() === option.value"
                      (click)="scope.set(option.value)">{{ option.label }}</button>
            }
          </div>
        }
        <div class="seg" role="group" aria-label="How important">
          <button type="button" [class.on]="severity() === 'INFO'" [attr.aria-pressed]="severity() === 'INFO'" (click)="severity.set('INFO')">Info</button>
          <button type="button" [class.on]="severity() === 'IMPORTANT'" [attr.aria-pressed]="severity() === 'IMPORTANT'"
                  (click)="severity.set('IMPORTANT')" title="Stays on players' screens until they dismiss it"><app-icon name="alert" size="sm" />Important</button>
        </div>
        <span class="grow"></span>
        @if (text().length > max - 200) {<span class="small muted num">{{ max - text().length }}</span>}
        <button type="submit" class="btn sm primary" [disabled]="!ready()">
          @if (posting()) {<app-icon name="spinner" size="sm" [spin]="true" />}Post</button>
      </div>
      @if (recent().length) {
        <ul class="recent" aria-label="Recent announcements">
          @for (item of recent(); track item.id) {
            <li class="row">
              <app-icon [name]="item.severity === 'IMPORTANT' ? 'alert' : 'bell'" size="sm" [class.s-warn]="item.severity === 'IMPORTANT'" />
              <span class="grow line" [title]="item.message">{{ line(item) }}</span>
              <span class="small muted">{{ item.roomId ? '' : 'Everyone · ' }}{{ when(item.createdAt) }}</span>
              @if (canDelete(item)) {
                <button type="button" class="act" (click)="list.remove(item)" title="Delete for everyone"
                        [attr.aria-label]="'Delete announcement: ' + line(item)"><app-icon name="trash" size="sm" /></button>
              }
            </li>
          }
        </ul>
      }
    </form>
  `,
  styles: `
    :host { display: block; }
    .compose { padding: 12px; }
    .controls { flex-wrap: wrap; gap: 8px; }
    .recent { list-style: none; margin: 0; padding: 6px 0 0; border-top: 1px solid var(--border); display: flex; flex-direction: column; gap: 2px; }
    .recent li { gap: 8px; flex-wrap: nowrap; min-width: 0; font-size: 13px; }
    .line { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .act { width: 26px; height: 26px; display: inline-grid; place-items: center; border: 0; border-radius: 6px; flex: none;
      background: transparent; color: var(--text-3); cursor: pointer; }
    .act:hover { background: var(--surface-2); color: var(--bad); }
    .act:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; }
  `,
})
export class AnnouncementComposeComponent {
  private readonly api = inject(AnnouncementsService);
  private readonly toast = inject(ToastService);
  protected readonly list = inject(AnnouncementList);

  /** The lab to post to; null when only "everyone" applies. */
  readonly roomId = input<string | null>(null);
  readonly roomName = input<string | null>(null);
  /** Admins may also post to everyone and delete site-wide announcements. */
  readonly canEveryone = input(false);

  protected readonly max = MAX;
  protected readonly when = ago;
  protected readonly text = signal('');
  protected readonly severity = signal<AnnouncementSeverity>('INFO');
  protected readonly scope = signal<Scope>('lab');
  protected readonly posting = signal(false);

  protected readonly scopes = computed(() => {
    const options: { value: Scope; label: string }[] = [];
    if (this.roomId()) options.push({ value: 'lab', label: 'This lab' });
    if (this.canEveryone()) options.push({ value: 'everyone', label: 'Everyone' });
    return options;
  });
  protected readonly ready = computed(() => !this.posting() && !!this.text().trim() && this.text().length <= MAX
    && this.scopes().some(option => option.value === this.scope()));
  protected readonly recent = computed(() => this.list.items().slice(0, RECENT));

  constructor() {
    effect(() => {
      const roomId = this.roomId();
      untracked(() => {
        this.scope.set(roomId ? 'lab' : 'everyone');
        this.list.load(roomId);
      });
    });
  }

  protected line(item: Announcement): string {
    return plainText(item.message);
  }

  protected canDelete(item: Announcement): boolean {
    return this.canEveryone() || !!item.roomId;
  }

  protected async post(): Promise<void> {
    if (!this.ready()) return;
    const roomId = this.scope() === 'lab' ? this.roomId() : null;
    this.posting.set(true);
    try {
      const saved = await firstValueFrom(this.api.post(roomId, this.text().trim(), this.severity()));
      this.list.add(saved);
      this.text.set('');
      this.severity.set('INFO');
      this.toast.success(roomId ? `Announced in ${this.roomName() || 'the lab'}` : 'Announced to everyone');
    } catch (error) {
      this.toast.error('The announcement could not be posted.', error);
    } finally {
      this.posting.set(false);
    }
  }
}
