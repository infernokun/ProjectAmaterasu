import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { placeholdersIn } from '../../../shared/markdown';
import { MarkdownComponent } from '../../../shared/ui/markdown.component';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentView } from '../data/play.models';
import { environmentStatus, trackerOf } from './environment-status';
import { bastionOf, loginUser } from './lab-view';
import { PasswordChipComponent } from './password-chip.component';
import { ACCESS_VERSION } from './access-version';

/**
 * Lab Markdown: a scenario or a question. {{address}}, {{port}}, {{username}} and {{subnet}} come from
 * the running environment; {{password}} is a masked chip that reveals on request. On a copy with player logins,
 * {{username}} is the viewer's own login, so it matches the password the chip shows.
 */
@Component({
  selector: 'app-lab-markdown',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [MarkdownComponent, PasswordChipComponent],
  template: `
    <app-markdown [source]="source()" [placeholder]="slot" />
    <ng-template #slot let-name let-code="code">
      @if (live()) {
        @if (name === 'password') {
          <app-password-chip [trackerId]="trackerId()!" />
        } @else if (values()[name]; as value) {
          <span class="ph-value">{{ value }}</span>
        } @else {
          <span class="ph-wait">not reported yet</span>
        }
      } @else if (code) {
        <span class="ph-tag" [title]="waiting()">‹{{ name }}›</span>
      } @else {
        <span class="ph-wait">{{ waiting() }}</span>
      }
    </ng-template>
  `,
  styles: `
    :host { display: block; }
    .ph-wait { font-style: italic; color: var(--text-3); font-family: var(--font-sans); }
    .ph-value { font-family: var(--font-mono); }
    .ph-tag { color: var(--text-3); font-style: italic; }
  `,
})
export class LabMarkdownComponent {
  readonly source = input<string | null>('');
  readonly environment = input<EnvironmentView | null>(null);
  /** The viewer may see how to get in: it is the copy they work in. */
  readonly canSeeLogin = input(false);

  private readonly api = inject(PlayApiService);
  private readonly version = inject(ACCESS_VERSION, { optional: true });
  private readonly tracker = computed(() => trackerOf(this.environment()));
  /** The viewer's login name, on a copy with player or team logins; null until the API has it. */
  private readonly ownUser = signal<string | null>(null);
  private readonly wantsOwnUser = computed(() => this.live() && (!!this.tracker()?.playerLogins || !!this.tracker()?.teamLogin)
    && placeholdersIn(this.source()).includes('username'));
  protected readonly trackerId = computed(() => this.tracker()?.id ?? null);
  protected readonly live = computed(() => !!this.trackerId() && this.canSeeLogin()
    && environmentStatus(this.tracker()) === 'RUNNING');
  protected readonly waiting = computed(() => {
    if (!this.environment()) return 'not used in this lab';
    return environmentStatus(this.tracker()) === 'RUNNING' && !this.canSeeLogin()
      ? 'shown to the copy\'s players' : 'available once the environment is running';
  });

  constructor() {
    let showing: string | null | undefined;
    effect(() => {
      const trackerId = this.trackerId();
      const wanted = this.wantsOwnUser();
      this.version?.();
      untracked(() => {
        // The same copy keeps its name on screen while it is read again
        if (trackerId !== showing || !wanted) this.ownUser.set(null);
        showing = trackerId;
        if (!wanted || !trackerId) return;
        this.api.access(trackerId).subscribe({
          next: access => { if (this.trackerId() === trackerId) this.ownUser.set(access.username ?? null); },
          error: () => { /* stays "not reported yet"; the access panel shows why */ },
        });
      });
    });
  }

  protected readonly values = computed<Record<string, string | null>>(() => {
    const tracker = this.tracker();
    const bastion = bastionOf(tracker);
    return {
      address: bastion?.accessAddress ?? null,
      port: bastion ? String(bastion.accessPort ?? 22) : null,
      username: this.wantsOwnUser() ? this.ownUser() : loginUser(tracker),
      subnet: bastion?.labSubnet ?? null,
    };
  });
}
