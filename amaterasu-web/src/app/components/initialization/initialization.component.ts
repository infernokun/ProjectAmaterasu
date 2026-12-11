import { ChangeDetectionStrategy, Component, effect, inject, input, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { NonNullableFormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { Router } from '@angular/router';
import { finalize } from 'rxjs';
import { errorMessage } from '../../core/http-error';
import { ApplicationInfo } from '../../models/application-info.model';
import { AppInitService } from '../../services/app-init.service';
import { IconComponent } from '../../shared/ui/icon.component';

/** Only a path in this app, so `next` cannot send anyone elsewhere. */
function safeNext(next: string | undefined): string {
  return next && next.startsWith('/') && !next.startsWith('//') && !next.startsWith('/init') ? next : '/home';
}

/** First run: names this installation. While the API cannot be reached, says so and keeps trying. */
@Component({
  selector: 'amaterasu-initialization',
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './initialization.component.html',
  styleUrl: './initialization.component.scss',
  imports: [ReactiveFormsModule, IconComponent],
})
export class InitializationComponent {
  private readonly appInitService = inject(AppInitService);
  private readonly router = inject(Router);

  /** Where to go once the API answers (query parameter). */
  readonly next = input<string>();

  protected readonly form = inject(NonNullableFormBuilder).group({
    name: ['', [Validators.required, Validators.maxLength(80)]],
    description: ['', [Validators.maxLength(200)]],
  });
  protected readonly busy = signal(false);
  protected readonly error = signal('');

  private readonly initialized = toSignal(this.appInitService.isInitialized(), { initialValue: false });
  protected readonly state = toSignal(this.appInitService.state$, { initialValue: 'loading' as const });

  constructor() {
    effect(() => {
      if (this.initialized()) {
        this.router.navigateByUrl(safeNext(this.next()));
      }
    });
  }

  protected retry(): void {
    this.appInitService.retryNow();
  }

  protected submit(): void {
    this.form.markAllAsTouched();
    if (this.form.invalid || this.busy()) {
      return;
    }
    const { name, description } = this.form.getRawValue();
    const info = new ApplicationInfo({ name: name.trim(), description: description.trim(), settings: '{}' });
    this.busy.set(true);
    this.error.set('');
    this.appInitService.createApplicationInfo(info)
      .pipe(finalize(() => this.busy.set(false)))
      .subscribe({
        next: response => {
          this.appInitService.applicationInfo$.next(new ApplicationInfo(response.data));
          this.appInitService.setInitialized(true);
        },
        error: error => this.error.set(errorMessage(error) ?? 'Setup could not be saved. Try again.'),
      });
  }

  protected nameMissing(): boolean {
    const control = this.form.controls.name;
    return control.invalid && control.touched;
  }
}
