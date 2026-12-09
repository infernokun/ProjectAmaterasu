import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, map } from 'rxjs';
import { ServerType } from '../../../enums/server-type.enum';
import { ApiResponse } from '../../../models/api-response.model';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { RemoteServer } from '../../../models/lab/remote-server.model';
import { Team } from '../../../models/team.model';
import { EnvironmentService } from '../../../services/environment.service';
import {
  AnswerResult, ChallengeSolve, EnvironmentActionResult, EnvironmentView, LabAccess, LabCard, LabChallenge, LabFiles, RoomLive, RoomOverview,
  Roster, RoomStandings, RunResult,
} from './play.models';

/** HTTP for the Play and Run screens. */
export type EnvironmentAction = 'start' | 'pause' | 'stop' | 'rebuild';

@Injectable({ providedIn: 'root' })
export class PlayApiService {
  private readonly http = inject(HttpClient);
  private readonly environment = inject(EnvironmentService);

  private url(path: string): string {
    return `${this.environment.settings?.restUrl}${path}`;
  }

  private data<T>(request: Observable<ApiResponse<T>>): Observable<T> {
    return request.pipe(map(response => response.data));
  }

  /** Every lab with the caller's environment status and progress. */
  cards(): Observable<LabCard[]> {
    return this.data(this.http.get<ApiResponse<LabCard[]>>(this.url('/room/cards'))).pipe(map(cards => cards ?? []));
  }

  labEnvironment(roomId: string): Observable<EnvironmentView | null> {
    return this.data(this.http.get<ApiResponse<EnvironmentView | null>>(this.url(`/room/${roomId}/environment`)));
  }

  /**
   * Starts, pauses, stops or rebuilds one copy of the lab's environment: 'shared', 'solo', 'team:<id>' or 'player:<id>'.
   * Only admins and the lab's facilitators may. fresh: start a new copy on another server, as the copy's
   * own server is offline. rebuild: destroy the copy and start it fresh on the same server; scores stay.
   */
  environmentAction(roomId: string, action: EnvironmentAction, target?: string, fresh?: boolean): Observable<EnvironmentActionResult> {
    return this.data(this.http.post<ApiResponse<EnvironmentActionResult>>(this.url(`/room/${roomId}/environment/${action}`),
      { ...(target ? { target } : {}), ...(fresh ? { fresh } : {}) }));
  }

  /** Leaves the waiting line; staff may name someone else's copy. */
  leaveLine(roomId: string, target?: string): Observable<EnvironmentActionResult> {
    return this.data(this.http.post<ApiResponse<EnvironmentActionResult>>(this.url(`/room/${roomId}/environment/leave-line`),
      target ? { target } : {}));
  }

  /** A player opened a running lab: the API starts or queues their copy. Does nothing while the lab is not running. */
  arrive(roomId: string): Observable<EnvironmentActionResult> {
    return this.envPost(roomId, 'arrive');
  }

  /** Starts or resumes the lab for players; a roster prepares those copies too, and save keeps it as the lab's roster. */
  startLab(roomId: string, roster?: Roster & { save?: boolean }): Observable<EnvironmentActionResult> {
    return this.envPost(roomId, 'lab/start', roster ? { roster } : {});
  }

  pauseLab(roomId: string): Observable<EnvironmentActionResult> {
    return this.envPost(roomId, 'lab/pause');
  }

  /** Stops every copy and empties the line. */
  stopLab(roomId: string): Observable<EnvironmentActionResult> {
    return this.envPost(roomId, 'lab/stop');
  }

  prepareCopies(roomId: string, roster: Roster & { save: boolean }): Observable<EnvironmentActionResult> {
    return this.envPost(roomId, 'lab/prepare', roster);
  }

  /** Saves the lab's roster; an empty one clears it. */
  saveRoster(roomId: string, roster: Roster): Observable<EnvironmentActionResult> {
    return this.envPost(roomId, 'lab/roster', roster);
  }

  private envPost(roomId: string, path: string, body: object = {}): Observable<EnvironmentActionResult> {
    return this.data(this.http.post<ApiResponse<EnvironmentActionResult>>(this.url(`/room/${roomId}/environment/${path}`), body));
  }

  /** Pushes a copy's automatic pause back by its environment's extend step; returns the copy as a raw tracker. */
  extendCopy(trackerId: string): Observable<unknown> {
    return this.data(this.http.post<ApiResponse<unknown>>(this.url(`/lab-tracker/${trackerId}/extend`), {}));
  }

  /** A lab file's bytes; the API needs the bearer token, so it is fetched rather than linked. */
  downloadFile(roomId: string, fileId: string): Observable<Blob> {
    return this.http.get(this.url(`/room/${roomId}/files/${fileId}`), { responseType: 'blob' });
  }

  overview(roomId: string): Observable<RoomOverview> {
    return this.data(this.http.get<ApiResponse<RoomOverview>>(this.url(`/room/${roomId}/overview`)));
  }

  solves(roomId: string, challengeId: string): Observable<ChallengeSolve[]> {
    return this.data(this.http.get<ApiResponse<ChallengeSolve[]>>(this.url(`/room/${roomId}/challenges/${challengeId}/solves`)));
  }

  standings(roomId: string): Observable<RoomStandings> {
    return this.data(this.http.get<ApiResponse<RoomStandings>>(this.url(`/room/${roomId}/standings`)));
  }

  live(roomId: string): Observable<RoomLive> {
    return this.data(this.http.get<ApiResponse<RoomLive>>(this.url(`/room/${roomId}/live`)));
  }

  submitFlag(roomId: string, challengeId: string, flag: string): Observable<AnswerResult> {
    return this.data(this.http.post<ApiResponse<AnswerResult>>(this.url('/answer'), { roomId, questionId: challengeId, flag }));
  }

  /** Runs the lab's checker in the player's copy: with code for a CODE question, without for a CHECK one. */
  run(roomId: string, challengeId: string, code: string | null): Observable<RunResult> {
    return this.data(this.http.post<ApiResponse<RunResult>>(this.url('/answer/run'),
      { roomId, questionId: challengeId, ...(code !== null ? { code } : {}) }));
  }

  /** The code the player last ran for a question, or null. */
  lastCode(roomId: string, challengeId: string): Observable<string | null> {
    const params = new HttpParams().set('roomId', roomId).set('questionId', challengeId);
    return this.http.get<ApiResponse<{ code: string | null }>>(this.url('/answer/code'), { params })
      .pipe(map(response => response.data?.code ?? null));
  }

  unlockHint(roomId: string, userId: string, challengeId: string, hintId: string): Observable<unknown> {
    const params = new HttpParams().set('hintId', hintId).set('roomId', roomId).set('userId', userId).set('ctfEntityId', challengeId);
    return this.data(this.http.post<ApiResponse<unknown>>(this.url('/ctf-entity/use-hint'), {}, { params }));
  }

  awardPoints(roomId: string, userId: string, points: number, reason: string): Observable<{ points: number }> {
    return this.data(this.http.post<ApiResponse<{ points: number }>>(this.url(`/room/add-points/${roomId}/${userId}`), { points, reason }));
  }

  allTrackers(): Observable<LabTracker[]> {
    return this.data(this.http.get<ApiResponse<unknown[]>>(this.url('/lab-tracker/overview')))
      .pipe(map(trackers => (trackers ?? []).map(tracker => new LabTracker(tracker))));
  }

  /** Challenges that use a lab, limited by the API to what the caller may see. */
  challengesForLab(labId: string): Observable<LabChallenge[]> {
    return this.data(this.http.get<ApiResponse<LabChallenge[]>>(this.url(`/ctf-entity/by-lab/${labId}`)))
      .pipe(map(challenges => challenges ?? []));
  }

  tracker(trackerId: string): Observable<LabTracker> {
    return this.data(this.http.get<ApiResponse<unknown>>(this.url(`/lab-tracker/${trackerId}`)))
      .pipe(map(tracker => new LabTracker(tracker)));
  }

  /** The copy's VM login, password included: fetched only when someone asks to see or copy it. */
  access(trackerId: string): Observable<LabAccess> {
    return this.data(this.http.get<ApiResponse<LabAccess>>(this.url(`/lab-tracker/${trackerId}/access`)));
  }

  refreshTracker(trackerId: string): Observable<LabTracker> {
    return this.data(this.http.get<ApiResponse<unknown>>(this.url(`/lab-tracker/refresh/${trackerId}`)))
      .pipe(map(tracker => new LabTracker(tracker)));
  }

  restartService(trackerId: string, service: string): Observable<LabTracker> {
    return this.data(this.http.post<ApiResponse<unknown>>(this.url(`/lab-tracker/${trackerId}/restart/${encodeURIComponent(service)}`), {}))
      .pipe(map(tracker => new LabTracker(tracker)));
  }

  logs(trackerId: string, serverId: string, service = 'all'): Observable<string> {
    return this.data(this.http.get<ApiResponse<string>>(this.url(`/lab-tracker/logs/${trackerId}/${serverId}/${encodeURIComponent(service)}`)));
  }

  labFiles(trackerId: string, serverId: string): Observable<LabFiles> {
    return this.data(this.http.get<ApiResponse<LabFiles>>(this.url(`/lab-tracker/settings/${trackerId}/${serverId}`)));
  }

  uploadLabFile(trackerId: string, serverId: string, change: { serviceName: string; index: number; targetPath: string; directory: boolean }, file: File): Observable<unknown> {
    const form = new FormData();
    form.append('volumeChanges', JSON.stringify([{ ...change, fileName: file.name }]));
    form.append('files', file, file.name);
    return this.data(this.http.post<ApiResponse<unknown>>(this.url(`/lab-tracker/settings/${trackerId}/${serverId}`), form));
  }

  servers(type: ServerType): Observable<RemoteServer[]> {
    const params = new HttpParams().set('serverType', type);
    return this.data(this.http.get<ApiResponse<unknown[]>>(this.url('/remote-server'), { params }))
      .pipe(map(servers => (servers ?? []).map(server => new RemoteServer(server))));
  }

  teams(): Observable<Team[]> {
    return this.data(this.http.get<ApiResponse<unknown[]>>(this.url('/team')))
      .pipe(map(teams => (teams ?? []).map(team => new Team(team))));
  }
}
