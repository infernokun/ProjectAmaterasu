import { ChangeDetectionStrategy, Component, computed, effect, inject, input, output, signal, untracked } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { ApiResponse } from '../../../models/api-response.model';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { EnvironmentAction, PlayApiService } from '../data/play-api.service';
import { rebuildConfirm } from './copy-rebuild';
import { EnvironmentActionResult, EnvironmentCopy, EnvironmentStatus, EnvironmentView, WaitingCopy } from '../data/play.models';
import { CopyLifetimeComponent } from './copy-lifetime.component';
import { copyNeedText, moreCopiesText } from './copy-estimate';
import { ENVIRONMENT_STATUS_META, environmentStatus, trackerOf, windingDown, withTrackerChange } from './environment-status';
import { LabAccessComponent } from './lab-access.component';
import { LabRunComponent } from './lab-run.component';
import { LabLink, consoleVm, labConsoleLink, labDetailsLink } from './lab-address';
import { bastionOf, isVm, loginUser, mayOpenConsole, stopWarning } from './lab-view';
import { fitCell } from '../../admin/servers/availability';
import { RoomPlayStore } from '../rooms/room-play.store';
import { LabRunBusy, serverBusy } from './manage/lab-run-busy';

type Action = EnvironmentAction;

/** A start, or the start half of a rebuild. */
const starting = (action: Action | undefined) => action === 'start' || action === 'rebuild';

export const WAITING_NOTE = 'Waiting for your instructor to start this lab.';
export const PAUSED_NOTE = 'Your instructor paused this lab.';
export const FAILED_NOTE = 'Your copy could not start. Your instructor can start it again.';

/** 1st, 2nd, 3rd, 11th, 22nd. */
export function ordinal(n: number): string {
  const tens = n % 100;
  const suffix = tens >= 11 && tens <= 13 ? 'th' : ({ 1: 'st', 2: 'nd', 3: 'rd' } as Record<number, string>)[n % 10] ?? 'th';
  return `${n}${suffix}`;
}

/** How many copies a bulk action works on at once. */
export const BULK_AT_ONCE = 4;
const BULK_VERB: Record<BulkAction, { ing: string; done: string; not: string }> = {
  start: { ing: 'Starting', done: 'Started', not: 'Not started' },
  pause: { ing: 'Pausing', done: 'Paused', not: 'Not paused' },
  stop: { ing: 'Stopping', done: 'Stopped', not: 'Not stopped' },
  rebuild: { ing: 'Rebuilding', done: 'Rebuilt', not: 'Not rebuilt' },
};

/** A bulk action under way: how far it got, and the copies not sent yet. */
interface BulkRun {
  action: BulkAction;
  total: number;
  finished: number;
  failed: string[];
  skipped: number;
  queued: string[];
}

/** A bulk action the page was closed or reloaded in the middle of: the copies it never sent. */
export interface InterruptedBulk {
  action: BulkAction;
  labels: string[];
}

const bulkKey = (labId: string) => `amaterasu.bulk.${labId}`;

function readInterrupted(labId: string): InterruptedBulk | null {
  try {
    const raw = sessionStorage.getItem(bulkKey(labId));
    const saved = raw ? JSON.parse(raw) as InterruptedBulk : null;
    return saved?.labels?.length && BULK_VERB[saved.action] ? saved : null;
  } catch {
    return null;
  }
}

function writeInterrupted(labId: string, saved: InterruptedBulk | null): void {
  try {
    if (saved?.labels.length) sessionStorage.setItem(bulkKey(labId), JSON.stringify(saved));
    else sessionStorage.removeItem(bulkKey(labId));
  } catch {
    // Without storage a reload just cannot say what was left
  }
}

/** The key a player's place in line is busy under; their request names no target. */
const OWN = 'own';

type Bucket = 'running' | 'paused' | 'failed' | 'waiting' | 'notStarted';
export type CopyFilter = 'inUse' | Bucket | 'all';
type Kind = 'team' | 'player' | 'shared';
export type BulkAction = 'start' | 'pause' | 'stop' | 'rebuild';

/** One line of the copies table: a copy, a place in line, or a copy that is also in line. */
export interface CopyRow {
  target: string;
  label: string;
  kind: Kind;
  copy: EnvironmentCopy | null;
  wait: WaitingCopy | null;
  position: number | null;
  bucket: Bucket;
}

const kindOf = (target: string): Kind =>
  target === 'shared' ? 'shared' : target.startsWith('team:') ? 'team' : 'player';

let nextUid = 0;

/**
 * A lab's environment. Players see whether the lab runs, join it with a click (and come back to a paused
 * copy the same way), then their copy's status and how to get in, or their place in line. Admins and the
 * lab's facilitators start, pause and stop the lab, and get every copy with its own Start, Pause, Stop and Rebuild.
 */
@Component({
  selector: 'app-environment-bar',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { '(window:beforeunload)': 'beforeUnload($event)' },
  imports: [RouterLink, IconComponent, StatusBadgeComponent, LabAccessComponent, CopyLifetimeComponent, LabRunComponent],
  template: `
    <section class="card env stack" aria-label="Environment">
      <div class="row between head">
        <div class="row title">
          <div class="feed-ico"><app-icon [name]="vm() ? 'monitor' : 'compose'" /></div>
          <div class="stack tight">
            <div class="row tight-row">
              <strong>{{ environment().labName }}</strong>
              <app-status-badge [tone]="meta().tone" [label]="meta().label" />
              @if (status() === 'RUNNING' && !winding()) {
                <app-copy-lifetime [tracker]="tracker()" [allowExtend]="ownExtend()" (extended)="applyTracker($event)" />
              }
            </div>
            <span class="small muted">{{ modeLine() }}</span>
          </div>
        </div>
        <div class="row actions">
          @if (status() === 'RUNNING' && !winding() && consoleLink(); as link) {
            <a class="btn primary" [routerLink]="link.commands" [queryParams]="link.queryParams"><app-icon name="terminal" />Open console</a>
          }
          @if (detailsLink(); as link) {
            <a class="btn ghost" [routerLink]="link.commands" [queryParams]="link.queryParams" title="Services, VMs and how to get in">Details</a>
          }
        </div>
      </div>
      @if (status() === 'RUNNING' && !winding() && tracker(); as t) {
        @if (hasLogin()) {
          <app-lab-access [tracker]="t" [compact]="true" />
        }
      }
      @if (environment().canControl) {
        @if (environment().labRun) {
          <app-lab-run [labId]="labId()" [environment]="environment()" (changed)="changed.emit($event)" />
        }
        @if (status() === 'STARTING') {
          <div class="small dim">Building the environment. This usually takes a minute or two.</div>
        } @else if (status() === 'PAUSED' && tracker()?.autoPauseReason; as reason) {
          <div class="small dim note auto-paused" role="status"><app-icon name="clock" size="sm" />{{ reason }}. Progress is kept.</div>
        } @else if (environment().note) {
          <div class="small dim">{{ environment().note }}</div>
        }
      } @else {
        <div class="player stack tight" aria-label="Your copy">
          @switch (labState()) {
            @case ('STOPPED') {
              @if (winding()) {
                <div class="small dim note lab-state" role="status"><app-icon name="spinner" size="sm" [spin]="true" />Your instructor stopped this lab. Your copy is shutting down.</div>
              } @else {
                <div class="small dim note lab-state" role="status"><app-icon name="clock" size="sm" />{{ waitingNote }}</div>
              }
            }
            @case ('PAUSED') {
              @if (winding()) {
                <div class="small dim note lab-state" role="status"><app-icon name="spinner" size="sm" [spin]="true" />Your instructor is pausing this lab. Your copy pauses in a moment and keeps your progress.</div>
              } @else {
                <div class="small dim note lab-state" role="status"><app-icon name="pause" size="sm" />{{ pausedNote }}</div>
              }
            }
            @default {
              @if (status() !== 'STARTING' && status() !== 'RUNNING' && environment().linePosition; as place) {
                <div class="banner line-wait" role="status" aria-atomic="true">
                  <app-icon name="clock" size="sm" />
                  <div class="stack tight">
                    <strong>{{ lineLine(place) }}</strong>
                    <span class="small dim">Your copy starts by itself when {{ atCap() ? 'one' : 'room' }} frees up, and you get a notification.</span>
                  </div>
                  <button type="button" class="btn sm" [disabled]="!!busy()[own]" (click)="leaveLine()">
                    @if (busy()[own]) {<app-icon name="spinner" size="sm" [spin]="true" />}Leave line</button>
                </div>
              } @else if (!joined()) {
                @if (!environment().note) {
                <div class="banner join-lab" role="status">
                  <app-icon name="play" size="sm" />
                  <div class="stack tight">
                    <strong>This lab is running</strong>
                    <span class="small dim">{{ joinLine() }}</span>
                  </div>
                  <button type="button" class="btn sm primary" [disabled]="!!busy()[own]" (click)="join()">
                    @if (busy()[own]) {<app-icon name="spinner" size="sm" [spin]="true" />}Join lab</button>
                </div>
                }
              } @else if (status() === 'FAILED') {
                <div class="small dim note copy-state" role="status"><app-icon name="alert" size="sm" />{{ environment().note || failedNote }}</div>
              } @else if (status() === 'PAUSED') {
                <div class="banner rejoin" role="status">
                  <app-icon name="pause" size="sm" />
                  <span class="small dim grow">{{ tracker()?.autoPauseReason ? tracker()!.autoPauseReason + '. ' : '' }}Your copy is paused; your progress is kept.</span>
                  <button type="button" class="btn sm primary" [disabled]="!!busy()[own]" (click)="join()">
                    @if (busy()[own]) {<app-icon name="spinner" size="sm" [spin]="true" />} @else {<app-icon name="play" size="sm" />}Resume my copy</button>
                </div>
              } @else if (status() === 'STARTING' || busy()[own]) {
                <div class="small dim note copy-state" role="status"><app-icon name="spinner" size="sm" [spin]="true" />{{ startingLine() }}</div>
              } @else if (status() === 'NOT_RUNNING' && !environment().note) {
                <div class="banner rejoin" role="status">
                  <span class="small dim grow">{{ environment().mode === 'SHARED' ? 'You are not in the shared copy right now.' : 'Your copy is not running.' }}</span>
                  <button type="button" class="btn sm primary" (click)="join()"><app-icon name="play" size="sm" />Rejoin</button>
                </div>
              }
            }
          }
          @if (extraNote(); as note) {
            <div class="small dim note server-note" role="status"><app-icon name="alert" size="sm" />{{ note }}</div>
          }
        </div>
      }

      @if (environment().canControl && (copies().length || waiting().length || testCopies().length)) {
        <div class="copies stack tight" aria-label="Copies">
          <div class="row between copies-head">
            <div class="row tight-row">
              <span class="nav-label" id="{{ uid }}-caption">{{ environment().mode === 'SHARED' ? 'Shared copy' : 'Copies' }}</span>
              @if (environment().mode !== 'SHARED') {
                <span class="small muted summary">{{ summary() }}</span>
              }
            </div>
          </div>
          @if (runsOn().length) {
            <div class="row runs small" aria-label="Servers this environment can run on">
              <span class="muted">Can run on</span>
              @for (server of runsOn(); track server.serverId) {
                <span class="chip" [class]="'s-' + server.cell.tone" [title]="server.serverName + ': ' + server.cell.detail">
                  <app-icon [name]="server.ready ? 'check' : 'close'" size="sm" />{{ server.serverName }}@if (!server.ready) {<span class="chip-note">· {{ server.cell.label }}</span>}</span>
              }
            </div>
          }
          @if (needsNewCopy()) {
            @if (environment().cannotStart; as why) {
              <div class="banner warn placement" role="status"><app-icon name="alert" size="sm" /><div>{{ why }}</div></div>
            } @else if (environment().startsOn; as server) {
              <div class="small dim placement" role="status"><app-icon name="server" size="sm" />New copies start on <strong class="mono">{{ server }}</strong></div>
            }
          }
          @if (capacityLine(); as line) {
            <div class="small dim capacity"><app-icon name="layers" size="sm" />{{ line }}</div>
          }
          @if (environment().mode !== 'SHARED') {
            <div class="row filters">
              <div class="seg" role="group" aria-label="Show copies">
                @for (option of filterOptions(); track option.value) {
                  <button type="button" [class.on]="filter() === option.value" [attr.aria-pressed]="filter() === option.value"
                          [attr.data-filter]="option.value" (click)="setFilter(option.value)">{{ option.label }} <span class="num dim">{{ option.count }}</span></button>
                }
              </div>
              @if (hasBothKinds()) {
                <div class="seg" role="group" aria-label="Teams or players">
                  @for (option of kindOptions; track option.value) {
                    <button type="button" [class.on]="kind() === option.value" [attr.aria-pressed]="kind() === option.value"
                            (click)="setKind(option.value)">{{ option.label }}</button>
                  }
                </div>
              }
              @if (rows().length > searchFrom) {
                <input class="input search" type="search" placeholder="Find a team or player" aria-label="Find a team or player"
                       [value]="query()" (input)="setQuery($any($event.target).value)">
              }
            </div>
          }
          @if (interrupted(); as left) {
            <div class="banner warn interrupted" role="status">
              <app-icon name="alert" size="sm" />
              <div class="grow small">The page was closed or reloaded during a bulk {{ bulkVerb[left.action].ing.toLowerCase() }}.
                {{ bulkVerb[left.action].not }}: {{ left.labels.join(', ') }}.</div>
              <button type="button" class="btn sm ghost" (click)="dismissInterrupted()">Dismiss</button>
            </div>
          }
          @if (bulkRun(); as run) {
            <div class="row bulk" role="status" aria-live="polite">
              <app-icon name="spinner" size="sm" [spin]="true" />
              <strong class="small">{{ bulkVerb[run.action].ing }} · {{ run.finished }} of {{ run.total }} done</strong>
              @if (run.failed.length) {<span class="small bad">{{ run.failed.length }} did not work</span>}
              @if (run.queued.length) {<span class="small muted">Keep this page open until the rest are sent.</span>}
            </div>
          } @else if (selectedRows().length) {
            <div class="row bulk" role="group" aria-label="Selected copies">
              <strong class="small">{{ selectedRows().length }} selected</strong>
              @if (hiddenSelected(); as hidden) {<span class="small muted">· {{ hidden }} hidden by the filter, left out</span>}
              @for (action of bulkActions(); track action.action) {
                <button type="button" class="btn sm" [class.danger]="action.action === 'stop' || action.action === 'rebuild'"
                        (click)="runBulk(action.action)">{{ action.label }} {{ action.count }}</button>
              }
              <button type="button" class="btn sm ghost" (click)="selected.set([])">Clear</button>
            </div>
          }
          @if (visibleRows().length) {
            <div class="table-wrap" tabindex="0" role="region" [attr.aria-labelledby]="uid + '-caption'">
              <table class="t copies-table">
                <thead>
                  <tr>
                    @if (selectable()) {
                      <th class="pick"><label class="check"><input type="checkbox" [checked]="allVisibleSelected()" [disabled]="!!bulkRun()"
                          [indeterminate]="someVisibleSelected()" (change)="toggleAll($any($event.target).checked)"
                          aria-label="Select every copy shown"></label></th>
                    }
                    <th scope="col">{{ environment().mode === 'SHARED' ? 'Copy' : 'Team or player' }}</th>
                    <th scope="col">Status</th>
                    <th scope="col">Server</th>
                    <th scope="col" class="r"><span class="visually-hidden">Actions</span></th>
                  </tr>
                </thead>
                <tbody>
                  @for (row of visibleRows(); track row.target; let i = $index) {
                    <tr class="copy" [class.waiting]="row.bucket === 'waiting'" [attr.data-target]="row.copy ? row.target : null"
                        [attr.data-line]="row.wait ? row.target : null">
                      @if (selectable()) {
                        <td class="pick">
                          @if (row.copy && row.bucket !== 'waiting') {
                            <label class="check"><input type="checkbox" [checked]="isSelected(row.target)" [disabled]="!!bulkRun()"
                                (change)="toggle(row.target, $any($event.target).checked)" [attr.aria-label]="'Select ' + row.label"></label>
                          }
                        </td>
                      }
                      <th scope="row" class="name">
                        <strong>{{ row.label }}</strong>
                        @if (row.kind !== 'shared') {
                          <span class="small muted kind">{{ kindLine(row) }}</span>
                        }
                      </th>
                      <td class="state">
                        @if (row.bucket === 'waiting') {
                          <app-status-badge tone="work" [label]="'Waiting · ' + ordinal(row.position!)" />
                        } @else if (row.copy; as copy) {
                          <app-status-badge [tone]="copyMeta(copy).tone" [label]="copyMeta(copy).label" />
                          @if (bulkFailed()[copy.target]; as why) {<span class="small bad bulk-failed">{{ why }}</span>}
                          @if (copyTrackers().get(copy.target); as t) {
                            @if (copyStatus(copy) === 'RUNNING') {
                              <app-copy-lifetime [tracker]="t" [allowExtend]="true" (extended)="applyTracker($event)" />
                            } @else if (copyStatus(copy) === 'PAUSED' && t.autoPauseReason) {
                              <span class="small muted reason">{{ t.autoPauseReason }}</span>
                            }
                          }
                        }
                      </td>
                      <td class="server">
                        @if (row.copy?.server; as server) {
                          <span class="small on mono" [class.down]="!row.copy!.serverOnline">{{ server }}@if (!row.copy!.serverOnline) { (offline)}</span>
                        } @else {
                          <span class="small dim">—</span>
                        }
                      </td>
                      <td class="r acts">
                        <div class="row copy-actions">
                          @if (row.bucket === 'waiting') {
                            <button type="button" class="btn sm ghost" [disabled]="!!busy()['line:' + row.target]"
                                    (click)="takeOutOfLine(row.wait!)" [attr.aria-label]="'Take ' + row.label + ' out of the line'">Take out</button>
                          } @else if (row.copy; as copy) {
                            @if (busy()[copy.target]; as action) {
                              <button type="button" class="btn sm" disabled><app-icon name="spinner" size="sm" [spin]="true" />{{ busyLabels[action] }}</button>
                            } @else if (isQueued(copy.target)) {
                              <button type="button" class="btn sm" disabled><app-icon name="clock" size="sm" />Queued</button>
                            } @else if (labBusy()) {
                              <button type="button" class="btn sm" disabled title="Wait until the lab finishes {{ busyLabels[labBusy()!].toLowerCase() }}">{{ busyLabels[labBusy()!] }} lab…</button>
                            } @else if (stranded(copy)) {
                              @if (copy.freshOn) {
                                <button type="button" class="btn sm primary" (click)="startFresh(copy)"><app-icon name="play" size="sm" />Start fresh on {{ copy.freshOn }}</button>
                              } @else {
                                <button type="button" class="btn sm" disabled [attr.title]="copy.server + ' is offline and no other server can run this'"><app-icon name="play" size="sm" />Start</button>
                              }
                            } @else {
                              @switch (copyStatus(copy)) {
                                @case ('NOT_RUNNING') {
                                  <button type="button" class="btn sm primary" [disabled]="!!environment().cannotStart"
                                          [attr.title]="environment().cannotStart || null" (click)="act(copy, 'start')"><app-icon name="play" size="sm" />Start</button>
                                }
                                @case ('FAILED') {
                                  <button type="button" class="btn sm primary" [disabled]="!copy.server && !!environment().cannotStart"
                                          [attr.title]="copy.server ? null : environment().cannotStart || null" (click)="act(copy, 'start')"><app-icon name="play" size="sm" />{{ copy.server ? 'Start again' : 'Start a fresh copy' }}</button>
                                }
                                @case ('PAUSED') {
                                  <button type="button" class="btn sm primary" (click)="act(copy, 'start')"><app-icon name="play" size="sm" />Resume</button>
                                }
                                @case ('RUNNING') {
                                  <button type="button" class="btn sm" (click)="act(copy, 'pause')"><app-icon name="pause" size="sm" />Pause</button>
                                }
                              }
                              @if (hasMore(copy)) {
                                <button type="button" class="iconbtn more" [attr.popovertarget]="uid + '-menu-' + i"
                                        [attr.aria-label]="'More for ' + copy.label"><app-icon name="more" size="sm" /></button>
                                <div class="more-menu" popover="auto" [id]="uid + '-menu-' + i" #menu>
                                  @if (copyStatus(copy) === 'RUNNING' || copyStatus(copy) === 'PAUSED') {
                                    <button type="button" class="btn sm ghost danger" (click)="closeMenu(menu); stop(copy)"><app-icon name="stop" size="sm" />Stop</button>
                                  }
                                  @if (copy.server && copyStatus(copy) !== 'NOT_RUNNING') {
                                    <button type="button" class="btn sm ghost" (click)="closeMenu(menu); rebuild(copy)" [attr.aria-label]="'Rebuild ' + copy.label">
                                      <app-icon name="refresh" size="sm" />Rebuild</button>
                                  }
                                  @if (copy.trackerId && copyStatus(copy) !== 'NOT_RUNNING') {
                                    <a class="btn sm ghost" [routerLink]="['/labs', labId(), 'details']" [queryParams]="{ copy: copy.trackerId }"
                                       (click)="closeMenu(menu)" [attr.aria-label]="'Details of ' + copy.label">Details</a>
                                  }
                                </div>
                              }
                            }
                          }
                        </div>
                      </td>
                    </tr>
                  }
                </tbody>
              </table>
            </div>
          } @else {
            <div class="small muted empty" role="status">{{ emptyLine() }}
              @if (filter() === 'inUse' && counts().notStarted) {
                <button type="button" class="btn sm ghost" (click)="setFilter('notStarted')">Show the {{ counts().notStarted }} not started</button>
              }
            </div>
          }
          @if (testCopies().length) {
            <div class="stack tight test-copies" aria-labelledby="{{ uid }}-tests">
              <div class="row tight-row">
                <span class="nav-label" id="{{ uid }}-tests">Test copies</span>
                <span class="small muted">Authors trying this lab. They use room on the servers but are not counted above.</span>
              </div>
              @for (copy of testCopies(); track copy.target) {
                <div class="row test-copy" [attr.data-target]="copy.target">
                  <strong class="grow">{{ copy.label }}</strong>
                  <app-status-badge [tone]="copyMeta(copy).tone" [label]="copyMeta(copy).label" />
                  @if (copy.server) {<span class="small on mono">{{ copy.server }}</span>}
                  @if (busy()[copy.target]) {
                    <button type="button" class="btn sm" disabled><app-icon name="spinner" size="sm" [spin]="true" />Stopping</button>
                  } @else {
                    <button type="button" class="btn sm ghost danger" (click)="stopTest(copy)" [attr.aria-label]="'Stop ' + copy.label">
                      <app-icon name="stop" size="sm" />Stop</button>
                  }
                </div>
              }
            </div>
          }
        </div>
      }
    </section>
  `,
  styles: `
    :host { display: block; }
    .head { gap: 12px; align-items: flex-start; }
    .title { gap: 12px; flex-wrap: nowrap; align-items: center; }
    .tight-row { gap: 8px; align-items: center; }
    .actions, .copy-actions { gap: 8px; }
    .note { display: flex; gap: 6px; align-items: center; }
    .placement, .capacity { display: flex; gap: 6px; align-items: center; }
    .runs { gap: 6px; flex-wrap: wrap; align-items: center; }
    .chip-note { font-weight: 500; opacity: .85; }
    .on { color: var(--text-3); }
    .on.down { color: var(--bad); }
    .copies { border-top: 1px solid var(--border); padding-top: 10px; }
    .test-copies { border-top: 1px dashed var(--border); padding-top: 8px; }
    .test-copy { gap: 8px; align-items: center; }
    .copies-head { flex-wrap: wrap; }
    .filters, .bulk { gap: 8px; flex-wrap: wrap; align-items: center; }
    .filters .search { flex: 1 1 180px; max-width: 260px; }
    .bulk { padding: 6px 10px; border-radius: 8px; background: var(--accent-soft); }
    .bulk .bad, .bulk-failed { color: var(--bad); }
    .interrupted { display: flex; gap: 8px; align-items: center; }
    .interrupted .grow { flex: 1; min-width: 0; }
    .copies-table { container-type: inline-size; }
    .copies-table th.name { font-weight: inherit; text-align: left; white-space: nowrap; }
    .copies-table .kind { display: block; }
    .copies-table .state { min-width: 0; }
    .copies-table .state > * { margin-inline-end: 6px; vertical-align: middle; }
    .copies-table .pick { width: 1%; }
    .copies-table .acts { width: 1%; white-space: nowrap; }
    .copy-actions { justify-content: flex-end; flex-wrap: nowrap; }
    .iconbtn.more { width: 32px; height: 32px; }
    .more-menu { padding: 6px; border: 1px solid var(--border-2); border-radius: 10px; background: var(--surface);
      color: var(--text); box-shadow: 0 8px 24px rgb(0 0 0 / .25); }
    .more-menu:popover-open { display: flex; flex-direction: column; gap: 2px; min-width: 150px; }
    .more-menu .btn { justify-content: flex-start; }
    @supports (position-area: block-end) {
      .more-menu { inset: auto; margin: 4px 0; position-area: block-end span-inline-start;
        position-try-fallbacks: flip-block, flip-inline, flip-block flip-inline; }
    }
    .empty { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
    .line-wait, .join-lab { display: flex; gap: 10px; align-items: flex-start; }
    .line-wait > .stack, .join-lab > .stack { flex: 1; min-width: 0; }
    .rejoin { display: flex; gap: 10px; align-items: center; }
    .rejoin .grow { flex: 1; min-width: 0; }
    app-lab-run { border-top: 1px solid var(--border); padding-top: 10px; }
    @media (max-width: 560px) {
      .line-wait, .join-lab, .rejoin { flex-wrap: wrap; }
    }
  `,
})
export class EnvironmentBarComponent {
  private readonly api = inject(PlayApiService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  readonly labId = input.required<string>();
  readonly environment = input.required<EnvironmentView>();
  readonly changed = output<EnvironmentView>();

  private readonly lab = inject(RoomPlayStore, { optional: true });
  private readonly labRunBusy = inject(LabRunBusy);
  /** The lab's own name for confirms; the environment's when the lab page is not around. */
  private readonly roomName = computed(() => {
    const room = this.lab?.overview()?.room;
    return room?.id === this.labId() ? room.name : this.environment().labName;
  });
  /** A lab-wide start, pause or stop runs; copy actions wait for it. */
  protected readonly labBusy = computed(() => this.labRunBusy.of(this.labId()) ?? serverBusy(this.environment().labRun));

  protected readonly waitingNote = WAITING_NOTE;
  protected readonly pausedNote = PAUSED_NOTE;
  protected readonly failedNote = FAILED_NOTE;
  protected readonly own = OWN;
  protected readonly ordinal = ordinal;
  protected readonly busyLabels: Record<Action, string> = { start: 'Starting', pause: 'Pausing', stop: 'Stopping', rebuild: 'Rebuilding' };
  /** Requests in flight, by copy target. */
  protected readonly busy = signal<Record<string, Action>>({});
  protected readonly uid = `env-${nextUid++}`;
  /** The search box shows from this many rows. */
  protected readonly searchFrom = 8;
  protected readonly filter = signal<CopyFilter>('inUse');
  protected readonly kind = signal<'both' | 'team' | 'player'>('both');
  protected readonly query = signal('');
  protected readonly selected = signal<string[]>([]);
  protected readonly bulkVerb = BULK_VERB;
  /** The bulk action under way; null when none is. */
  protected readonly bulkRun = signal<BulkRun | null>(null);
  /** Why each copy of the last bulk action did not work, by target. */
  protected readonly bulkFailed = signal<Record<string, string>>({});
  /** What a bulk action left unsent when the page was closed or reloaded. */
  protected readonly interrupted = signal<InterruptedBulk | null>(null);
  protected readonly kindOptions = [
    { value: 'both' as const, label: 'Both' }, { value: 'team' as const, label: 'Teams' }, { value: 'player' as const, label: 'Players' },
  ];

  protected readonly tracker = computed(() => trackerOf(this.environment()));
  protected readonly copies = computed<EnvironmentCopy[]>(() => this.environment().copies ?? []);
  /** Authors' test copies: listed apart, with Stop only. */
  protected readonly testCopies = computed<EnvironmentCopy[]>(() => this.environment().testCopies ?? []);
  protected readonly copyTrackers = computed(() => new Map([...this.copies(), ...this.testCopies()]
    .map(copy => [copy.target, copy.tracker ? new LabTracker(copy.tracker) : null] as const)));
  /** Players extend their team's or the solo copy; a shared copy only those who run the lab. */
  protected readonly ownExtend = computed(() => this.environment().mode !== 'SHARED' || this.environment().canControl);
  /** The viewer's own copy among the copies; the shared one in a shared lab. */
  private readonly ownTarget = computed(() => {
    const environment = this.environment();
    if (environment.mode === 'SHARED') return 'shared';
    return this.copies().find(copy => copy.trackerId && copy.trackerId === environment.trackerId)?.target ?? null;
  });
  protected readonly status = computed(() => {
    const own = this.ownTarget();
    return environmentStatus(this.tracker(), own && starting(this.busy()[own]) ? 'STARTING' : null);
  });
  /** A player's copy still pausing or going away after the lab was paused or stopped. */
  protected readonly winding = computed(() => windingDown(this.environment()));
  protected readonly meta = computed(() => {
    const winding = this.winding();
    return winding ? { label: winding === 'pause' ? 'Pausing' : 'Stopping', tone: 'work' as const } : ENVIRONMENT_STATUS_META[this.status()];
  });
  protected readonly vm = computed(() => this.environment().labType === 'VIRTUAL_MACHINE');
  /** A copy with nothing deployed starts where new copies do, so that is worth saying. */
  protected readonly needsNewCopy = computed(() => this.copies()
    .some(copy => !copy.server && ['NOT_RUNNING', 'FAILED'].includes(this.copyStatus(copy))));
  /** Servers of the environment's kind and whether it can start on each; ready ones first. */
  protected readonly runsOn = computed(() => (this.environment().servers ?? [])
    .flatMap(server => server.environments.filter(fit => fit.fit !== 'WRONG_TYPE').map(fit => ({
      serverId: server.serverId, serverName: server.serverName, ready: fit.fit === 'READY' && !server.noNewLabs,
      cell: fitCell(fit, server),
    })))
    .sort((a, b) => Number(b.ready) - Number(a.ready) || a.serverName.localeCompare(b.serverName)));

  protected readonly waiting = computed<WaitingCopy[]>(() => this.environment().line ?? []);

  /** Every copy and every place in line, as one list; a copy that waits shows as waiting. */
  protected readonly rows = computed<CopyRow[]>(() => {
    const line = this.waiting();
    const place = new Map(line.map((wait, i) => [wait.target, { wait, position: i + 1 }] as const));
    const rows: CopyRow[] = this.copies().map(copy => {
      const queued = place.get(copy.target);
      return { target: copy.target, label: copy.label, kind: kindOf(copy.target), copy, wait: queued?.wait ?? null,
        position: queued?.position ?? null, bucket: queued && this.copyStatus(copy) === 'NOT_RUNNING' ? 'waiting' : this.bucketOf(copy) };
    });
    const listed = new Set(rows.map(row => row.target));
    line.forEach((wait, i) => {
      if (!listed.has(wait.target)) {
        rows.push({ target: wait.target, label: wait.label, kind: kindOf(wait.target), copy: null, wait, position: i + 1, bucket: 'waiting' });
      }
    });
    return rows;
  });
  protected readonly counts = computed(() => {
    const counts: Record<Bucket | 'inUse' | 'all', number> = { running: 0, paused: 0, failed: 0, waiting: 0, notStarted: 0, inUse: 0, all: 0 };
    for (const row of this.rowsOfKind()) {
      counts[row.bucket]++;
      counts.all++;
      if (row.bucket !== 'notStarted') counts.inUse++;
    }
    return counts;
  });
  /** "6 running · 1 waiting · 4 not started". */
  protected readonly summary = computed(() => {
    const counts = this.counts();
    const parts = ([['running', 'running'], ['paused', 'paused'], ['failed', 'failed'], ['waiting', 'waiting'],
      ['notStarted', 'not started']] as const).filter(([key]) => counts[key]).map(([key, label]) => `${counts[key]} ${label}`);
    const cap = this.capLine();
    return [...parts, ...(cap ? [cap] : [])].join(' · ');
  });
  protected readonly filterOptions = computed(() => {
    const counts = this.counts();
    const options: { value: CopyFilter; label: string; count: number }[] = [
      { value: 'inUse', label: 'In use', count: counts.inUse },
      { value: 'running', label: 'Running', count: counts.running },
      { value: 'paused', label: 'Paused', count: counts.paused },
      { value: 'failed', label: 'Failed', count: counts.failed },
      { value: 'waiting', label: 'Waiting', count: counts.waiting },
      { value: 'notStarted', label: 'Not started', count: counts.notStarted },
      { value: 'all', label: 'All', count: counts.all },
    ];
    return options.filter(option => ['inUse', 'all'].includes(option.value) || option.count || option.value === this.filter());
  });
  protected readonly hasBothKinds = computed(() => {
    const kinds = new Set(this.rows().map(row => row.kind));
    return kinds.has('team') && kinds.has('player');
  });
  private readonly rowsOfKind = computed(() => {
    const kind = this.kind();
    return kind === 'both' || !this.hasBothKinds() ? this.rows() : this.rows().filter(row => row.kind === kind);
  });
  /** A shared lab has one copy and shows it whatever its state. */
  protected readonly visibleRows = computed(() => {
    if (this.environment().mode === 'SHARED') return this.rows();
    const filter = this.filter();
    const query = this.query().trim().toLowerCase();
    return this.rowsOfKind()
      .filter(row => filter === 'all' || (filter === 'inUse' ? row.bucket !== 'notStarted' : row.bucket === filter))
      .filter(row => !query || row.label.toLowerCase().includes(query));
  });
  protected readonly emptyLine = computed(() => {
    if (this.query().trim()) return 'No team or player by that name here.';
    return this.filter() === 'inUse' ? 'No copy is running or waiting.' : 'No copies here.';
  });
  protected readonly selectable = computed(() => this.environment().mode !== 'SHARED');
  private readonly selectableVisible = computed(() =>
    this.visibleRows().filter(row => row.copy && row.bucket !== 'waiting').map(row => row.target));
  /** Selected copies on screen; a bulk action never reaches rows the filter or search hides. */
  protected readonly selectedRows = computed(() => {
    const chosen = new Set(this.selected());
    return this.visibleRows().filter(row => row.copy && row.bucket !== 'waiting' && chosen.has(row.target));
  });
  protected readonly hiddenSelected = computed(() => this.selected().length - this.selectedRows().length);
  protected readonly allVisibleSelected = computed(() => {
    const visible = this.selectableVisible();
    const chosen = new Set(this.selected());
    return visible.length > 0 && visible.every(target => chosen.has(target));
  });
  protected readonly someVisibleSelected = computed(() =>
    !this.allVisibleSelected() && this.selectableVisible().some(target => this.selected().includes(target)));
  /** What the selected copies can do, with how many each applies to. */
  protected readonly bulkActions = computed(() => {
    const copies = this.selectedRows().map(row => row.copy!);
    const actions: { action: BulkAction; label: string; count: number }[] = [
      { action: 'start', label: 'Start', count: copies.filter(copy => this.canBulk(copy, 'start')).length },
      { action: 'pause', label: 'Pause', count: copies.filter(copy => this.canBulk(copy, 'pause')).length },
      { action: 'stop', label: 'Stop', count: copies.filter(copy => this.canBulk(copy, 'stop')).length },
      { action: 'rebuild', label: 'Rebuild', count: copies.filter(copy => this.canBulk(copy, 'rebuild')).length },
    ];
    return actions.filter(action => action.count);
  });
  protected readonly labState = computed(() => this.environment().labState ?? 'STOPPED');
  /** A player joins each session before they get a copy; staff never need to. */
  protected readonly joined = computed(() => this.environment().joined === true);
  protected readonly joinLine = computed(() => {
    const environment = this.environment();
    if (environment.mode === 'SHARED') return 'Join to get your login to the shared copy.';
    return environment.copyLabel && environment.copyLabel !== 'Your copy'
      ? `Join to work in ${environment.copyLabel}.` : 'Join to start your own copy.';
  });
  /** "3 of 6 copies running", for a lab with a copy per team or player and a limit. */
  protected readonly capLine = computed(() => {
    const environment = this.environment();
    return environment.mode !== 'SHARED' && environment.copyLimit
      ? `${environment.copiesRunning} of ${environment.copyLimit} copies running` : null;
  });
  protected readonly startingLine = computed(() =>
    this.environment().mode === 'SHARED' ? 'The shared copy is starting…' : 'Your copy is starting…');
  /** The server's note, unless it already shows as why the copy failed. */
  protected readonly extraNote = computed(() => {
    const environment = this.environment();
    if (!environment.note) return null;
    // A stopped or paused lab already says so on its own line
    if (environment.note === WAITING_NOTE || environment.note === PAUSED_NOTE) return null;
    return this.labState() === 'RUNNING' && !environment.linePosition && this.status() === 'FAILED' ? null : environment.note;
  });

  protected readonly modeLine = computed(() => {
    const environment = this.environment();
    const label = environment.copyLabel ?? (environment.mode === 'SHARED' ? 'Shared copy' : null);
    if (environment.mode === 'SHARED') return `${label} · one copy for everyone in this lab`;
    const cap = this.capLine();
    const rest = `each team, and each player without one, gets its own copy${cap ? ` · ${cap}` : ''}`;
    return label ? `${label} · ${rest}` : rest.charAt(0).toUpperCase() + rest.slice(1);
  });

  protected readonly hasLogin = computed(() => !!bastionOf(this.tracker()) || !!loginUser(this.tracker()));

  /** A VM lab opens its console; a container lab its services. */
  protected readonly consoleLink = computed<LabLink | null>(() => {
    const tracker = this.tracker();
    if (!tracker?.id) return null;
    if (!isVm(tracker.labStarted)) return labDetailsLink(this.labId());
    if (!mayOpenConsole(tracker, this.environment().canControl)) return null;
    const vm = consoleVm(tracker);
    return vm ? labConsoleLink(this.labId(), vm.vmid) : null;
  });

  protected readonly detailsLink = computed<LabLink | null>(() =>
    this.tracker()?.id && this.status() === 'RUNNING' ? labDetailsLink(this.labId()) : null);

  /** An extended copy, applied to the viewer's copy and the list of copies. */
  protected applyTracker(tracker: LabTracker): void {
    this.changed.emit(withTrackerChange(this.environment(), this.labId(), tracker, false, null));
  }

  protected copyStatus(copy: EnvironmentCopy): EnvironmentStatus {
    const tracker = this.copyTrackers().get(copy.target) ?? null;
    return environmentStatus(tracker, starting(this.busy()[copy.target]) ? 'STARTING' : null);
  }

  /** Deployed on a server that is offline: Start or Resume cannot reach it. */
  protected stranded(copy: EnvironmentCopy): boolean {
    return !!copy.server && copy.serverOnline === false && this.copyStatus(copy) !== 'NOT_RUNNING';
  }

  private bucketOf(copy: EnvironmentCopy): Bucket {
    switch (this.copyStatus(copy)) {
      case 'RUNNING': case 'STARTING': return 'running';
      case 'PAUSED': return 'paused';
      case 'FAILED': return 'failed';
      default: return 'notStarted';
    }
  }

  /** "Team · 3 members" or "Player". */
  protected kindLine(row: CopyRow): string {
    if (row.kind === 'player') return row.target === 'solo' ? 'Players without a team' : 'Player';
    const members = row.copy?.members;
    return members ? `Team · ${members} ${members === 1 ? 'member' : 'members'}` : 'Team';
  }

  constructor() {
    effect(() => {
      const labId = this.labId();
      untracked(() => this.interrupted.set(this.environment().canControl ? readInterrupted(labId) : null));
    });
  }

  protected setFilter(filter: CopyFilter): void {
    this.filter.set(filter);
    this.selected.set([]);
  }

  protected setKind(kind: 'both' | 'team' | 'player'): void {
    this.kind.set(kind);
    this.selected.set([]);
  }

  protected setQuery(query: string): void {
    this.query.set(query);
    this.selected.set([]);
  }

  protected isQueued(target: string): boolean {
    return !!this.bulkRun()?.queued.includes(target);
  }

  protected dismissInterrupted(): void {
    writeInterrupted(this.labId(), null);
    this.interrupted.set(null);
  }

  /** Copies of a bulk action not sent yet are lost on reload, so the browser asks first. */
  protected beforeUnload(event: BeforeUnloadEvent): void {
    if (this.bulkRun()?.queued.length) event.preventDefault();
  }

  protected isSelected(target: string): boolean {
    return this.selected().includes(target);
  }

  protected toggle(target: string, on: boolean): void {
    this.selected.update(chosen => on ? [...new Set([...chosen, target])] : chosen.filter(t => t !== target));
  }

  protected toggleAll(on: boolean): void {
    const visible = this.selectableVisible();
    this.selected.update(chosen => on ? [...new Set([...chosen, ...visible])] : chosen.filter(t => !visible.includes(t)));
  }

  /** Stop, Rebuild and Details live behind the row's More button. */
  protected hasMore(copy: EnvironmentCopy): boolean {
    const status = this.copyStatus(copy);
    return status === 'RUNNING' || status === 'PAUSED' || (!!copy.server && status !== 'NOT_RUNNING')
      || (!!copy.trackerId && status !== 'NOT_RUNNING');
  }

  protected closeMenu(menu: HTMLElement): void {
    if (menu.matches(':popover-open')) menu.hidePopover();
  }

  private canBulk(copy: EnvironmentCopy, action: BulkAction): boolean {
    if (this.labBusy() || this.busy()[copy.target] || this.stranded(copy)) return false;
    const status = this.copyStatus(copy);
    switch (action) {
      case 'start': return (status === 'NOT_RUNNING' && !this.environment().cannotStart) || status === 'PAUSED'
        || (status === 'FAILED' && (!!copy.server || !this.environment().cannotStart));
      case 'pause': return status === 'RUNNING';
      case 'stop': return status === 'RUNNING' || status === 'PAUSED';
      case 'rebuild': return !!copy.server && status !== 'NOT_RUNNING';
    }
  }

  /** Runs one action on every selected copy it applies to, a few at a time; Stop and Rebuild ask once first. */
  protected async runBulk(action: BulkAction): Promise<void> {
    if (this.bulkRun()) return;
    const copies = this.selectedRows().map(row => row.copy!).filter(copy => this.canBulk(copy, action));
    if (!copies.length) return;
    const name = this.roomName();
    const n = copies.length;
    const what = `${n} ${n === 1 ? 'copy' : 'copies'}`;
    if (action === 'stop' || action === 'rebuild') {
      const choice = await firstValueFrom(this.confirm.open(action === 'stop' ? {
        title: `Stop ${what} of ${name}?`,
        message: `${copies.map(copy => copy.label).join(', ')} lose their progress in these copies. To keep it, pause instead.`,
        confirmLabel: 'Stop and destroy', alternativeLabel: 'Pause instead', typeToConfirm: name,
      } : {
        title: `Rebuild ${what} of ${name}?`,
        message: `${copies.map(copy => copy.label).join(', ')} get a fresh copy on the same server. Work inside the copies is lost; scores and answers stay.`,
        confirmLabel: n === 1 ? 'Rebuild' : `Rebuild ${n} copies`,
        icon: 'refresh',
        ...(n > 1 ? { typeToConfirm: name } : {}),
      }));
      if (choice === 'alternative') {
        await this.runEach(copies.filter(copy => this.copyStatus(copy) === 'RUNNING'), 'pause');
        return;
      }
      if (choice !== 'confirm') return;
    }
    await this.runEach(copies, action);
  }

  private async runEach(copies: EnvironmentCopy[], action: BulkAction): Promise<void> {
    if (!copies.length || this.bulkRun()) return;
    const labId = this.labId();
    const queue = [...copies];
    const labels = new Map(copies.map(copy => [copy.target, copy.label] as const));
    const update = (change: (run: BulkRun) => BulkRun) => {
      const run = this.bulkRun();
      if (!run) return;
      const next = change(run);
      this.bulkRun.set(next);
      writeInterrupted(labId, next.queued.length ? { action, labels: next.queued.map(target => labels.get(target) ?? target) } : null);
    };
    this.selected.set([]);
    this.bulkFailed.set({});
    this.dismissInterrupted();
    this.bulkRun.set({ action, total: copies.length, finished: 0, failed: [], skipped: 0, queued: copies.map(copy => copy.target) });
    update(run => run);
    const worker = async () => {
      for (let next = queue.shift(); next; next = queue.shift()) {
        const target = next.target;
        update(run => ({ ...run, queued: run.queued.filter(t => t !== target) }));
        // The copy may have changed since it was picked: started by hand, or stopped by someone else
        const copy = this.copies().find(c => c.target === target) ?? next;
        if (!this.canBulk(copy, action)) {
          update(run => ({ ...run, finished: run.finished + 1, skipped: run.skipped + 1 }));
          continue;
        }
        const failure = await this.request(copy, action);
        if (failure !== null) this.bulkFailed.update(failed => ({ ...failed, [target]: failure }));
        update(run => ({ ...run, finished: run.finished + 1, failed: failure === null ? run.failed : [...run.failed, copy.label] }));
      }
    };
    try {
      await Promise.all(Array.from({ length: Math.min(BULK_AT_ONCE, copies.length) }, worker));
    } finally {
      const run = this.bulkRun()!;
      this.bulkRun.set(null);
      writeInterrupted(labId, null);
      this.report(run);
    }
  }

  private report(run: BulkRun): void {
    const verb = BULK_VERB[run.action].done;
    const done = run.finished - run.failed.length - run.skipped;
    const copies = (n: number) => `${n} ${n === 1 ? 'copy' : 'copies'}`;
    const skipped = run.skipped ? ` ${copies(run.skipped)} changed meanwhile and ${run.skipped === 1 ? 'was' : 'were'} left alone.` : '';
    if (run.failed.length) {
      this.toast.show(`${verb} ${done} of ${copies(run.total)}. Did not work: ${run.failed.join(', ')}.${skipped}`, 'bad', 10000);
    } else if (run.skipped) {
      this.toast.show(`${verb} ${copies(done)}.${skipped}`, 'warn', 8000);
    } else {
      this.toast.success(`${verb} ${copies(done)}`);
    }
  }

  protected async startFresh(copy: EnvironmentCopy): Promise<void> {
    const name = this.environment().labName;
    const what = this.vm() ? 'VMs' : this.environment().labType === 'MIXED' ? 'VMs and containers' : 'containers';
    const choice = await firstValueFrom(this.confirm.open({
      title: `Start a fresh ${name} on ${copy.freshOn}?`,
      message: `${copy.label} is on ${copy.server}, which is offline. A fresh copy starts on ${copy.freshOn}, and progress in the old one is lost. `
        + `Its ${what} stay on ${copy.server} until someone deletes them there; the audit log lists them.`,
      confirmLabel: `Start on ${copy.freshOn}`,
    }));
    if (choice === 'confirm') await this.act(copy, 'start', true);
  }

  protected copyMeta(copy: EnvironmentCopy) {
    return ENVIRONMENT_STATUS_META[this.copyStatus(copy)];
  }

  protected async stop(copy: EnvironmentCopy): Promise<void> {
    const name = this.roomName();
    const tracker = copy.tracker ? new LabTracker(copy.tracker) : null;
    const lost = copy.target === 'shared' ? 'Everyone working in it loses their progress there.'
      : `${copy.label} loses its progress in this copy.`;
    const choice = await firstValueFrom(this.confirm.open({
      title: `Stop ${name}${copy.target === 'shared' ? '' : ` for ${copy.label}`}?`,
      message: `${tracker ? stopWarning(tracker) : ''} ${lost} To keep it, pause instead.`,
      confirmLabel: 'Stop and destroy',
      alternativeLabel: 'Pause instead',
      typeToConfirm: name,
    }));
    if (choice === 'confirm') await this.act(copy, 'stop');
    if (choice === 'alternative') await this.act(copy, 'pause');
  }

  protected async stopTest(copy: EnvironmentCopy): Promise<void> {
    const choice = await firstValueFrom(this.confirm.open({
      title: `Stop ${copy.label}?`,
      message: 'Its author loses whatever they changed in it. Their ticks stay.',
      confirmLabel: 'Stop test copy',
    }));
    if (choice === 'confirm') await this.act(copy, 'stop');
  }

  /** Destroys the copy and starts it fresh on the same server; scores stay. */
  protected async rebuild(copy: EnvironmentCopy): Promise<void> {
    const choice = await firstValueFrom(this.confirm.open(rebuildConfirm({ target: copy.target, label: copy.label, server: copy.server,
      members: copy.members })));
    if (choice === 'confirm') await this.act(copy, 'rebuild');
  }

  /** Joins the running lab, or comes back to it: the API starts, queues or resumes the player's copy. */
  protected async join(): Promise<void> {
    this.busy.update(busy => ({ ...busy, [OWN]: 'start' }));
    try {
      const result = await firstValueFrom(this.api.join(this.labId()));
      if (result.environment) this.changed.emit(result.environment);
      if (result.successful === false) this.toast.show(result.message || 'Could not join the lab. Try again.', 'bad', 6000);
    } catch (error) {
      this.reportFailure(error, 'Join');
    } finally {
      this.busy.update(({ [OWN]: _, ...rest }) => rest);
    }
  }

  protected async leaveLine(): Promise<void> {
    await this.lineAction(OWN, undefined, 'Your place');
  }

  protected async takeOutOfLine(wait: WaitingCopy): Promise<void> {
    await this.lineAction(`line:${wait.target}`, wait.target, wait.label);
  }

  /** "About 4 more copies fit · Each copy: 1.5 GB, 2 cores", for those who run the lab. */
  protected readonly capacityLine = computed(() => {
    const capacity = this.environment().capacity;
    const parts = [moreCopiesText(capacity), copyNeedText(capacity)].filter(part => !!part);
    return parts.length ? parts.join(' · ') : null;
  });

  /** The copy waits for the lab's cap on copies, not for room on the servers. */
  protected readonly atCap = computed(() => {
    const { copyLimit, copiesRunning } = this.environment();
    return !!copyLimit && copiesRunning >= copyLimit;
  });

  /** "All 6 copies are in use, you're 2nd in line", or the servers are full. */
  protected lineLine(place: number): string {
    return this.atCap()
      ? `All ${this.environment().copyLimit} copies are in use, you're ${ordinal(place)} in line`
      : `The lab's servers are full, you're ${ordinal(place)} in line`;
  }

  private async lineAction(key: string, target: string | undefined, label: string): Promise<void> {
    this.busy.update(busy => ({ ...busy, [key]: 'stop' }));
    try {
      const result = await firstValueFrom(this.api.leaveLine(this.labId(), target));
      if (result.environment) this.changed.emit(result.environment);
      this.toast.success(target ? `${label}: ${result.message}` : result.message);
    } catch (error) {
      this.reportFailure(error, label);
    } finally {
      this.busy.update(({ [key]: _, ...rest }) => rest);
    }
  }

  private reportFailure(error: unknown, label: string): void {
    const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
    if (body?.data?.environment) this.changed.emit(body.data.environment);
    this.toast.show(`${label}: ${errorMessage(error) ?? 'That did not work. Try again.'}`, 'bad', 6000);
  }

  protected async act(copy: EnvironmentCopy, action: Action, fresh = false): Promise<void> {
    const failure = await this.request(copy, action, fresh, true);
    if (failure !== null) this.toast.show(`${copy.label}: ${failure}`, 'bad', 6000);
  }

  /** Runs one copy action; null when it worked, else why not. */
  private async request(copy: EnvironmentCopy, action: Action, fresh = false, report = false): Promise<string | null> {
    this.busy.update(busy => ({ ...busy, [copy.target]: action }));
    try {
      const result = await firstValueFrom(fresh
        ? this.api.environmentAction(this.labId(), action, copy.target, true)
        : this.api.environmentAction(this.labId(), action, copy.target));
      if (result.environment) this.changed.emit(result.environment);
      if (result.successful === false) return result.message || 'That did not work. Try again.';
      if (report) this.toast.success(copy.target === 'shared' ? result.message : `${copy.label}: ${result.message}`);
      return null;
    } catch (error) {
      const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
      if (body?.data?.environment) this.changed.emit(body.data.environment);
      return errorMessage(error) ?? 'That did not work. Try again.';
    } finally {
      this.busy.update(({ [copy.target]: _, ...rest }) => rest);
    }
  }
}
