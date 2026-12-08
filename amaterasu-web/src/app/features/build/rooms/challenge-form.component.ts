import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { CodeEditorComponent } from '../../../shared/ui/code-editor.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { AuthoringService, QuestionKind } from './authoring.service';
import { DIFFICULTIES, wrapperParts } from './difficulties';
import { RoomEditorStore } from './room-editor.store';

/**
 * The fields of the question being edited in a RoomEditorStore: the full editor's form, and with
 * `quick` the lab page's quick edit (no schedule, files or solution notes).
 */
@Component({
  selector: 'app-challenge-form',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, CodeEditorComponent],
  templateUrl: './challenge-form.component.html',
  styles: `
    :host { display: block; }
    .wide { grid-column: 1 / -1; }
    .toggle-row { min-height: 40px; }
    .seg { flex-wrap: wrap; }
    .ed-row { display: grid; grid-template-columns: minmax(0, 1fr) 90px 120px 40px; gap: 10px; align-items: center; }
    .fl-row { display: grid; grid-template-columns: 88px minmax(0, 1fr) 104px 96px 80px 40px; gap: 12px; align-items: center; }
    .fl-row > :nth-child(3), .fl-row > :nth-child(4) { justify-self: center; }
    .test-row { flex-wrap: nowrap; align-items: center; }
    .pick[disabled] { opacity: .5; cursor: not-allowed; }
    /* A narrow pane or phone: the small columns shrink to fit */
    @container (max-width: 520px) {
      .fl-row { grid-template-columns: 72px minmax(0, 1fr) 44px 44px 64px 40px; gap: 8px; }
      .test-row { flex-wrap: wrap; }
      .ed-row { grid-template-columns: minmax(0, 1fr) 64px 72px 40px; gap: 8px; }
    }
    .card-body { container-type: inline-size; }
  `,
})
export class ChallengeFormComponent {
  protected readonly store = inject(RoomEditorStore);
  private readonly api = inject(AuthoringService);

  /** Leaves out the schedule, files and solution notes. */
  readonly quick = input(false);

  protected readonly difficulties = DIFFICULTIES;
  protected readonly kinds: { value: QuestionKind; label: string }[] = [
    { value: 'FLAG', label: 'Flag' }, { value: 'CODE', label: 'Code' }, { value: 'CHECK', label: 'Check' },
  ];
  protected readonly kindHelp = computed(() => {
    switch (this.store.draft()?.kind) {
      case 'CODE': return 'Players write code in the question; the lab\'s checker runs it in their own copy and judges what it does.';
      case 'CHECK': return 'Players press Check my work; the lab\'s checker inspects their copy.';
      default: return 'Players type a flag they found.';
    }
  });
  protected readonly wrapper = computed(() => wrapperParts(this.store.room()?.surroundTag ?? 'CTF{x}'));
  protected readonly visibility = computed(() => {
    const draft = this.store.draft();
    if (!draft) {
      return '';
    }
    if (!draft.visible) {
      return 'Hidden. Only authors can see it.';
    }
    const opens = draft.opens ? new Date(draft.opens) : null;
    if (opens && opens.getTime() > Date.now()) {
      return `Visible from ${opens.toLocaleString('en-GB', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}`;
    }
    return 'Visible now';
  });
  /** Names the question lists that the lab has no file for. */
  protected readonly missingAttachments = computed(() => {
    const names = new Set(this.store.files().map(file => file.name));
    return (this.store.draft()?.attachments ?? []).filter(name => !names.has(name));
  });

  protected readonly hasRegex = computed(() => (this.store.draft()?.flags ?? []).some(flag => flag.type === 'REGEX'));

  /** The lab's other questions, which this one can wait on. */
  protected readonly others = computed(() => this.store.challenges().filter(other => other.id && other.id !== this.store.draft()?.id));
  protected readonly requires = computed(() => this.store.draft()?.requires ?? []);
  /** Questions that already wait on this one, directly or through others; picking one would make a loop. */
  protected readonly waitsOnThis = computed(() => {
    const id = this.store.draft()?.id;
    const waiting = new Set<string>();
    if (!id) return waiting;
    const challenges = this.store.challenges();
    let grew = true;
    while (grew) {
      grew = false;
      for (const other of challenges) {
        if (!other.id || waiting.has(other.id)) continue;
        if ((other.requires ?? []).some(required => required === id || waiting.has(required))) {
          waiting.add(other.id);
          grew = true;
        }
      }
    }
    return waiting;
  });

  protected readonly testAnswer = signal('');
  protected readonly testing = signal(false);
  protected readonly testResult = signal<{ ok: boolean; text: string } | null>(null);

  constructor() {
    effect(() => {
      this.store.draft()?.id;
      untracked(() => {
        this.testAnswer.set('');
        this.testResult.set(null);
      });
    });
  }

  /** Checks the answer against the flags as they are in the form, on the server, as answering would. */
  protected async runTest(): Promise<void> {
    const draft = this.store.draft();
    const answer = this.testAnswer().trim();
    if (!draft || !answer) return;
    const flags = draft.flags.filter(flag => flag.flag.trim());
    this.testing.set(true);
    try {
      const result = await firstValueFrom(this.api.testAnswer(this.store.room()?.id || null, flags, answer));
      this.testResult.set(result.matches
        ? { ok: true, text: flags.length > 1 ? `Accepted by flag ${(result.flagIndex ?? 0) + 1}` : 'Accepted' }
        : { ok: false, text: 'Not accepted' });
    } catch (error) {
      this.testResult.set({ ok: false, text: errorMessage(error) ?? 'The answer could not be tested.' });
    } finally {
      this.testing.set(false);
    }
  }

  protected setKind(kind: QuestionKind): void {
    const draft = this.store.draft();
    if (!draft || draft.kind === kind) return;
    this.store.patch({ kind, language: kind === 'CODE' ? draft.language ?? 'python' : draft.language });
  }

  protected value(event: Event): string {
    return (event.target as HTMLInputElement).value;
  }

  protected number(event: Event): number {
    return Number((event.target as HTMLInputElement).value);
  }

  /** An empty attempts box means unlimited. */
  protected attempts(event: Event): number | null {
    const raw = (event.target as HTMLInputElement).value.trim();
    return raw === '' ? null : Number(raw);
  }

  protected checked(event: Event): boolean {
    return (event.target as HTMLInputElement).checked;
  }
}
