import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core';

export interface DonutSegment {
  label: string;
  value: number;
  /** A CSS colour, usually a token. */
  color: string;
}

/** A ring of segments with a figure in the middle and a legend beside it. */
@Component({
  selector: 'app-donut',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="donut">
      <svg viewBox="0 0 42 42" role="img" [attr.aria-label]="label()">
        <circle class="track" cx="21" cy="21" r="15.915" />
        @for (arc of arcs(); track arc.label) {
          <circle class="arc" cx="21" cy="21" r="15.915" [style.stroke]="arc.color"
                  [attr.stroke-dasharray]="arc.dash" [attr.stroke-dashoffset]="arc.offset" />
        }
        <text class="mid num" x="21" y="22.5" text-anchor="middle">{{ center() }}</text>
        @if (caption()) {
          <text class="cap" x="21" y="27.6" text-anchor="middle">{{ caption() }}</text>
        }
      </svg>
      <ul class="legend">
        @for (segment of segments(); track segment.label) {
          <li><span class="key" [style.background]="segment.color"></span>{{ segment.label }} <span class="num muted">{{ segment.value }}</span></li>
        }
      </ul>
    </div>
  `,
  styles: `
    :host { display: block; }
    .donut { display: flex; flex-wrap: wrap; align-items: center; gap: 20px; }
    svg { width: 140px; height: 140px; flex: none; }
    .track { fill: none; stroke: var(--surface-3); stroke-width: 6; }
    .arc { fill: none; stroke-width: 6; }
    .mid { fill: var(--text); font-size: 6.4px; font-weight: 600; font-family: var(--font-mono); }
    .cap { fill: var(--text-3); font-size: 3.1px; font-family: var(--font-sans); }
    .legend { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 8px; font-size: var(--fs-sm); min-width: 0; }
    .legend li { display: flex; align-items: center; gap: 8px; }
    .key { width: 10px; height: 10px; border-radius: 2px; flex: none; }
  `,
})
export class DonutComponent {
  readonly segments = input.required<DonutSegment[]>();
  readonly center = input('');
  readonly caption = input('');
  readonly label = input('');

  /** The circle's circumference is 100, so a segment's length is its percentage; it starts at twelve o'clock. */
  protected readonly arcs = computed(() => {
    const total = this.segments().reduce((sum, segment) => sum + Math.max(0, segment.value), 0);
    if (!total) return [];
    let start = 0;
    return this.segments().filter(segment => segment.value > 0).map(segment => {
      const length = (segment.value / total) * 100;
      const arc = { label: segment.label, color: segment.color, dash: `${length} ${100 - length}`, offset: 25 - start };
      start += length;
      return arc;
    });
  });
}
