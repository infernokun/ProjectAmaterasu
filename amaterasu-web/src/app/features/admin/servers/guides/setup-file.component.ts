import { ChangeDetectionStrategy, Component, computed, inject, input, signal } from '@angular/core';
import { httpResource } from '@angular/common/http';
import { Clipboard } from '@angular/cdk/clipboard';
import { IconComponent } from '../../../../shared/ui/icon.component';
import { SETUP_BASE, fileName } from './setup-files';

/**
 * A setup file or command to copy: a file under assets/server-setup (shown as served, with a
 * download link), or a command given as text.
 */
@Component({
  selector: 'app-setup-file',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <figure class="block">
      <figcaption class="row between head">
        <span class="row name">
          <app-icon [name]="path() ? 'file' : 'terminal'" size="sm" />
          <span class="mono">{{ title() }}</span>
          @if (installTo()) {
            <span class="small muted">→ <span class="mono">{{ installTo() }}</span></span>
          }
        </span>
        <span class="row actions">
          @if (url(); as href) {
            <a class="btn sm ghost" [href]="href" [attr.download]="saveAs()"><app-icon name="download" size="sm" />Download</a>
          }
          <span class="copy">
            <button type="button" class="btn sm ghost" (click)="copy()" [disabled]="!content()"
                    [attr.aria-label]="'Copy ' + title()" [attr.data-copied]="state() === 'ok' ? '' : null">
              <app-icon [name]="state() === 'ok' ? 'check' : 'copy'" size="sm" />Copy
            </button>
            <span class="tip small" role="status" [class.s-bad]="state() === 'failed'">{{ message() }}</span>
          </span>
        </span>
      </figcaption>
      @if (file.error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>Could not load {{ title() }}.</div></div>
      } @else {
        <pre class="code" tabindex="0" [attr.aria-label]="title()" [attr.aria-busy]="file.isLoading()">{{ content() }}</pre>
      }
    </figure>
  `,
  styles: `
    :host { display: block; min-width: 0; }
    .block { margin: 0; display: flex; flex-direction: column; gap: 6px; }
    .head { flex-wrap: wrap; gap: 8px; }
    .name { gap: 6px; min-width: 0; flex-wrap: wrap; }
    .actions { gap: 4px; }
    .copy { position: relative; display: inline-flex; align-items: center; gap: 6px; }
    .tip { min-width: 4.5em; color: var(--ok); }
    pre { max-height: 420px; }
    pre:focus-visible { outline: 2px solid var(--focus); outline-offset: 1px; }
  `,
})
export class SetupFileComponent {
  private readonly clipboard = inject(Clipboard);

  /** A file under assets/server-setup, e.g. "docker/compose.yml". */
  readonly path = input<string>();
  /** A command to show instead of a file. */
  readonly text = input<string>();
  /** The caption; defaults to the file's name. */
  readonly label = input<string>();
  readonly installTo = input<string>();

  protected readonly url = computed(() => (this.path() ? SETUP_BASE + this.path() : undefined));
  protected readonly file = httpResource.text(() => this.url());
  protected readonly content = computed(() => this.text() ?? (this.file.hasValue() ? this.file.value() : ''));
  protected readonly title = computed(() => this.label() ?? (this.path() ? fileName(this.path()!) : 'Command'));
  protected readonly saveAs = computed(() => (this.path() ? fileName(this.path()!) : null));

  protected readonly state = signal<'idle' | 'ok' | 'failed'>('idle');
  protected readonly message = computed(() => ({ idle: '', ok: 'Copied', failed: 'Copy failed' })[this.state()]);
  private timer?: ReturnType<typeof setTimeout>;

  protected copy(): void {
    clearTimeout(this.timer);
    this.state.set(this.clipboard.copy(this.content()) ? 'ok' : 'failed');
    this.timer = setTimeout(() => this.state.set('idle'), 2000);
  }
}
