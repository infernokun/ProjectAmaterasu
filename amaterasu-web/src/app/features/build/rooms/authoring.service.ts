import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, map } from 'rxjs';
import { DifficultyLevel } from '../../../enums/difficulty-level.enum';
import { ApiResponse } from '../../../models/api-response.model';
import { EnvironmentService } from '../../../services/environment.service';

export type EnvironmentMode = 'NONE' | 'SHARED' | 'PER_TEAM' | 'PER_PLAYER';
export type TeamCredit = 'SEE_TEAMMATES' | 'SHARED_SOLVES';
/** STATIC matches the text; REGEX matches the whole answer against a pattern. */
export type FlagType = 'STATIC' | 'REGEX';

/** A lab's clock, scoreboard freeze and answer rate, saved as a whole. Times are ISO instants; null is no limit. */
export interface RoomRules {
  opensAt: string | null;
  closesAt: string | null;
  freezeAt: string | null;
  /** 0 or null lets players answer as fast as they like. */
  answersPerMinute: number | null;
}

/** A lab as authors edit it. It is stored as a room; its environment is a lab definition. */
export interface AuthorRoom {
  id: string;
  name: string;
  surroundTag: string;
  updatedAt: string | null;
  scenario: string;
  /** Staff-only notes; GET /room/{id} never carries them, so they load from their own endpoint. */
  adminScenario: string;
  environmentMode: EnvironmentMode;
  environmentId: string | null;
  /** How site-wide teams count in this lab. */
  teamCredit: TeamCredit;
  /** Drafts are only seen by authors and the lab's facilitators. */
  published: boolean;
  opensAt?: string | null;
  closesAt?: string | null;
  freezeAt?: string | null;
  answersPerMinute?: number | null;
  /** Labels players filter the Labs list by, in this order. */
  categories?: string[];
  /** PER_TEAM and PER_PLAYER: how many copies run at once, a team's counting once; null for no lab limit. */
  maxPlayerCopies?: number | null;
  /** Starts the lab at opensAt and stops it at closesAt. */
  autoRun?: boolean;
  /** Pausing the lab also closes its questions; machines pause either way. */
  pauseStopsAnswers?: boolean;
}

/** Fields a lab edit can send; left out ones stay as they are. */
export interface RoomChanges {
  name?: string;
  surroundTag?: string;
  scenario?: string;
  /** Empty clears it. */
  adminScenario?: string;
  environmentMode?: EnvironmentMode;
  environmentId?: string | null;
  teamCredit?: TeamCredit;
  published?: boolean;
  /** Replaces the clock, freeze and answer rate. */
  rules?: RoomRules;
  /** Replaces the categories; empty clears them. */
  categories?: string[];
  /** PER_TEAM and PER_PLAYER: the running copy limit; 0 clears it. */
  maxPlayerCopies?: number;
  autoRun?: boolean;
  pauseStopsAnswers?: boolean;
}

export interface AuthorFlag {
  flag: string;
  caseSensitive: boolean;
  surroundWithTag: boolean;
  weight: number;
  /** STATIC when left out. */
  type?: FlagType;
}

export interface AuthorHint {
  /** Kept so hints players already paid for keep their history. */
  id?: string;
  hint: string;
  cost: number;
  unlockAfterAttempts: number;
}

/** An account picked as a room's facilitator. */
export interface Person {
  id: string;
  username: string;
}

/** An environment (lab definition) a lab can run. */
export interface LabOption {
  id: string;
  name: string;
  published: boolean;
  labType?: string | null;
  /** On a shared copy, players may open the VMs' consoles too. */
  sharedConsolesForPlayers?: boolean;
}

/** FLAG: players submit a flag. CODE: they write code the lab's runner judges. CHECK: the runner inspects their copy. */
export type QuestionKind = 'FLAG' | 'CODE' | 'CHECK';
export const CHECK_ID = /^[a-z0-9][a-z0-9-]{0,63}$/;

export interface AuthorChallenge {
  id?: string;
  kind: QuestionKind;
  /** CODE: only python for now. */
  language: string | null;
  starterCode: string;
  /** CODE and CHECK: passed to the lab's amaterasu-check. */
  checkId: string;
  roomId: string | null;
  /** The lab players use for it, or null. */
  labId: string | null;
  question: string;
  category: string;
  difficultyLevel: DifficultyLevel;
  points: number;
  /** Null for unlimited attempts. */
  maxAttempts: number | null;
  /** Markdown. */
  description: string;
  visible: boolean;
  /** "yyyy-MM-dd HH:mm:ss" in UTC, as the API stores it. */
  releaseDate: string | null;
  expirationDate: string | null;
  solutionExplanation: string;
  author: string | null;
  flags: AuthorFlag[];
  hints: AuthorHint[];
  solveCount: number;
  attemptCount: number;
  /** Names of lab files players download for it. */
  attachments: string[];
  /** Questions in the lab to solve before this one opens. */
  requires?: string[];
}

/** How an author logs in to their test copy, as a player of their own copy would. */
export interface TryLogin {
  username: string | null;
  password: string | null;
  address: string | null;
  port: number | null;
  bastion: string | null;
}

/** The caller's test copy. */
export interface TestCopy {
  trackerId: string;
  /** 'test:<userId>'. */
  target: string;
  status: 'NOT_RUNNING' | 'STARTING' | 'RUNNING' | 'PAUSED' | 'FAILED';
  server: string | null;
  expiresAt: string | null;
  /** It runs another environment than the lab's now. */
  stale: boolean;
  /** The player terminal opens on bastionService. */
  terminal: boolean;
  bastionService: string | null;
  login: TryLogin | null;
  /** The raw lab tracker. */
  tracker: unknown;
}

/** One question in Try it. */
export interface TryQuestion {
  id: string;
  title: string;
  kind: QuestionKind;
  /** False with why: it can't be answered here yet and is left out of the count. */
  tryable: boolean;
  why: string | null;
  ticked: boolean;
  tickedAt: string | null;
  tickedBy: string | null;
}

/** An author's Try it for one lab. */
export interface TryItView {
  roomId: string;
  environmentId: string | null;
  environmentName: string | null;
  labType: string | null;
  /** The lab has an environment, so answers need a running test copy. */
  needsCopy: boolean;
  /** Why no test copy can start, such as "Build the machines first". */
  blocked: string | null;
  copy: TestCopy | null;
  questions: TryQuestion[];
  answered: number;
  tryable: number;
}

export interface TryAction {
  successful: boolean;
  message: string;
  view: TryItView;
}

export interface TryAnswer {
  correct: boolean;
  message: string;
  output: string | null;
  question: TryQuestion;
}

/** A file players download from a lab, without its bytes. */
export interface LabFileView {
  id: string;
  name: string;
  contentType: string | null;
  size: number;
  sha256: string | null;
}

/** Authoring endpoints for labs and their questions. Raw questions include flags, so creators only. */
@Injectable({ providedIn: 'root' })
export class AuthoringService {
  private readonly http = inject(HttpClient);
  private readonly env = inject(EnvironmentService);

  private url(path: string): string {
    return `${this.env.settings?.restUrl}${path}`;
  }

  rooms(): Observable<AuthorRoom[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/room')).pipe(map(r => (r.data ?? []).map(toRoom)));
  }

  room(roomId: string): Observable<AuthorRoom> {
    return this.http.get<ApiResponse<any>>(this.url(`/room/${roomId}`)).pipe(map(r => toRoom(r.data)));
  }

  /** The lab's staff-only notes; '' when it has none. */
  adminScenario(roomId: string): Observable<string> {
    return this.http.get<ApiResponse<{ adminScenario: string | null }>>(this.url(`/room/${roomId}/admin-scenario`))
      .pipe(map(r => r.data?.adminScenario ?? ''));
  }

  /** Every category in use across the labs the caller sees, for suggestions. */
  categories(): Observable<string[]> {
    return this.http.get<ApiResponse<string[]>>(this.url('/room/categories')).pipe(map(r => r.data ?? []));
  }

  createRoom(changes: RoomChanges): Observable<AuthorRoom> {
    return this.http.post<ApiResponse<any>>(this.url('/room'), changes).pipe(map(r => toRoom(r.data)));
  }

  updateRoom(roomId: string, changes: RoomChanges): Observable<AuthorRoom> {
    return this.http.put<ApiResponse<any>>(this.url(`/room/${roomId}`), changes).pipe(map(r => toRoom(r.data)));
  }

  deleteRoom(roomId: string): Observable<unknown> {
    return this.http.delete(this.url(`/room/${roomId}`));
  }

  /** How many players joined the room. */
  players(roomId: string): Observable<number> {
    return this.http.get<ApiResponse<unknown[]>>(this.url(`/room/scoreboard/${roomId}/users`)).pipe(map(r => (r.data ?? []).length));
  }

  facilitators(roomId: string): Observable<Person[]> {
    return this.http.get<ApiResponse<Person[]>>(this.url(`/room/${roomId}/facilitators`)).pipe(map(r => r.data ?? []));
  }

  /** Accounts with the Facilitator role, who can be assigned to a room. */
  facilitatorCandidates(): Observable<Person[]> {
    return this.http.get<ApiResponse<Person[]>>(this.url('/room/facilitator-candidates')).pipe(map(r => r.data ?? []));
  }

  setFacilitators(roomId: string, userIds: string[]): Observable<Person[]> {
    return this.http.put<ApiResponse<Person[]>>(this.url(`/room/${roomId}/facilitators`), { userIds }).pipe(map(r => r.data ?? []));
  }

  /** Saves the order players see the room's challenges in; every challenge in the room, once. */
  reorder(roomId: string, challengeIds: string[]): Observable<unknown> {
    return this.http.put(this.url(`/room/${roomId}/order`), { challengeIds });
  }

  labs(): Observable<LabOption[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/labs')).pipe(map(r => (r.data ?? [])
      .map(lab => ({ id: lab.id, name: lab.name ?? 'Untitled environment', published: lab.published === true, labType: lab.labType ?? null,
        sharedConsolesForPlayers: lab.sharedConsolesForPlayers === true }))
      .sort((a, b) => a.name.localeCompare(b.name))));
  }

  /** The Docker host a new environment of base machines is made on: an online one with the agent first. */
  machineHost(): Observable<string | null> {
    return this.http.get<ApiResponse<any[]>>(this.url('/remote-server')).pipe(map(r => {
      const hosts = (r.data ?? []).filter(server => server.serverType === 'DOCKER_HOST');
      const rank = (server: any) => (server.dockerConnection === 'AGENT' ? 0 : 2) + (server.remoteServerStats?.status === 'ACTIVE' ? 0 : 1);
      return [...hosts].sort((a, b) => rank(a) - rank(b))[0]?.id ?? null;
    }));
  }

  /** A new, empty Docker environment built from base machines, named after the lab. */
  createMachineEnvironment(name: string, serverId: string): Observable<{ id: string; name: string }> {
    return this.http.post<ApiResponse<any>>(this.url('/labs'),
      { name, description: '', version: '1.0.0', labType: 'DOCKER_COMPOSE', capacity: 10, machines: true },
      { params: { remoteServerId: serverId } }).pipe(map(r => ({ id: r.data.id, name: r.data.name })));
  }

  /** Every challenge in every room, for the counts on the room list. */
  allChallenges(): Observable<AuthorChallenge[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/ctf-entity/full')).pipe(map(r => (r.data ?? []).map(toChallenge)));
  }

  challenges(roomId: string): Observable<AuthorChallenge[]> {
    return this.http.get<ApiResponse<any[]>>(this.url(`/ctf-entity/room/${roomId}`)).pipe(map(r => (r.data ?? []).map(toChallenge)));
  }

  create(challenge: AuthorChallenge): Observable<AuthorChallenge> {
    const body = {
      ...writable(challenge),
      roomId: challenge.roomId,
      author: challenge.author,
      hints: challenge.hints.map((hint, orderIndex) => ({ hint: hint.hint, cost: hint.cost, unlockAfterAttempts: hint.unlockAfterAttempts, orderIndex })),
    };
    return this.http.post<ApiResponse<any>>(this.url('/ctf-entity'), body).pipe(map(r => toChallenge(r.data)));
  }

  update(challenge: AuthorChallenge): Observable<AuthorChallenge> {
    return this.http.put<ApiResponse<any>>(this.url(`/ctf-entity/${challenge.id}`), writable(challenge)).pipe(map(r => toChallenge(r.data)));
  }

  delete(challengeId: string): Observable<unknown> {
    return this.http.delete(this.url(`/ctf-entity/${challengeId}`));
  }

  files(roomId: string): Observable<LabFileView[]> {
    return this.http.get<ApiResponse<LabFileView[]>>(this.url(`/room/${roomId}/files`)).pipe(map(r => r.data ?? []));
  }

  /** Uploads a lab file; a name that exists is replaced. */
  uploadFile(roomId: string, file: File, name?: string): Observable<LabFileView> {
    const form = new FormData();
    form.append('file', file, file.name);
    if (name) form.append('name', name);
    return this.http.post<ApiResponse<LabFileView>>(this.url(`/room/${roomId}/files`), form).pipe(map(r => r.data));
  }

  deleteFile(roomId: string, fileId: string): Observable<unknown> {
    return this.http.delete(this.url(`/room/${roomId}/files/${fileId}`));
  }

  /** Tries an answer against flags being edited, as answering would; an invalid regex is an error. */
  testAnswer(roomId: string | null, flags: AuthorFlag[], answer: string): Observable<{ matches: boolean; flagIndex: number | null }> {
    return this.http.post<ApiResponse<{ matches: boolean; flagIndex: number | null }>>(this.url('/ctf-entity/test-answer'),
      { roomId, answer, flags }).pipe(map(r => r.data));
  }

  /** Try it: the caller's test copy and which questions were answered in one. */
  tryIt(roomId: string): Observable<TryItView> {
    return this.http.get<ApiResponse<TryItView>>(this.url(`/room/${roomId}/try`)).pipe(map(r => r.data));
  }

  startTestCopy(roomId: string): Observable<TryAction> {
    return this.http.post<ApiResponse<TryAction>>(this.url(`/room/${roomId}/try/start`), {}).pipe(map(r => r.data));
  }

  stopTestCopy(roomId: string): Observable<TryAction> {
    return this.http.post<ApiResponse<TryAction>>(this.url(`/room/${roomId}/try/stop`), {}).pipe(map(r => r.data));
  }

  /** Checks an answer as a player's would be, without scoring; a correct one ticks the question. */
  tryAnswer(roomId: string, questionId: string, answer: string | null, code: string | null = null): Observable<TryAnswer> {
    return this.http.post<ApiResponse<TryAnswer>>(this.url(`/room/${roomId}/try/answer`), { questionId, answer, code })
      .pipe(map(r => r.data));
  }

  /** Adds challenges in one request; each one needs `room: { id }`. */
  importChallenges(challenges: object[]): Observable<number> {
    return this.http.post<ApiResponse<unknown[]>>(this.url('/ctf-entity/batch'), challenges).pipe(map(r => (r.data ?? []).length));
  }
}

function writable(challenge: AuthorChallenge) {
  const runs = challenge.kind !== 'FLAG';
  return {
    question: challenge.question,
    ctfType: runs ? challenge.kind : 'TEXT',
    language: challenge.kind === 'CODE' ? challenge.language ?? 'python' : null,
    starterCode: challenge.kind === 'CODE' && challenge.starterCode ? challenge.starterCode : null,
    checkId: runs ? challenge.checkId.trim() : null,
    category: challenge.category,
    difficultyLevel: challenge.difficultyLevel,
    points: challenge.points,
    maxAttempts: challenge.maxAttempts,
    description: challenge.description,
    visible: challenge.visible,
    releaseDate: challenge.releaseDate,
    expirationDate: challenge.expirationDate,
    solutionExplanation: challenge.solutionExplanation,
    labId: challenge.labId,
    attachments: challenge.attachments,
    flags: runs ? [] : challenge.flags,
    hints: challenge.hints,
    // Left out, the API keeps what the question has
    ...(challenge.requires ? { relatedChallengeIds: challenge.requires } : {}),
  };
}

export function toRoom(raw: any): AuthorRoom {
  return {
    id: raw.id, name: raw.name ?? 'Untitled lab', surroundTag: raw.surroundTag ?? 'CTF{x}', updatedAt: raw.updatedAt ?? null,
    scenario: raw.scenario ?? '', adminScenario: raw.adminScenario ?? '', environmentMode: raw.environmentId ? raw.environmentMode ?? 'NONE' : 'NONE',
    environmentId: raw.environmentId ?? null,
    teamCredit: raw.teamCredit ?? 'SEE_TEAMMATES',
    published: raw.published !== false,
    opensAt: raw.opensAt ?? null,
    closesAt: raw.closesAt ?? null,
    freezeAt: raw.freezeAt ?? null,
    answersPerMinute: raw.answersPerMinute ?? null,
    categories: Array.isArray(raw.categories) ? raw.categories : [],
    maxPlayerCopies: raw.maxPlayerCopies ?? null,
    autoRun: raw.autoRun !== false,
    pauseStopsAnswers: raw.pauseStopsAnswers !== false,
  };
}

export function kindOf(ctfType: unknown): QuestionKind {
  return ctfType === 'CODE' || ctfType === 'CHECK' ? ctfType : 'FLAG';
}

export function toChallenge(raw: any): AuthorChallenge {
  return {
    id: raw.id,
    kind: kindOf(raw.ctfType),
    language: raw.language ?? null,
    starterCode: raw.starterCode ?? '',
    checkId: raw.checkId ?? '',
    roomId: raw.room?.id ?? null,
    labId: raw.labId ?? null,
    question: raw.question ?? '',
    category: raw.category ?? '',
    difficultyLevel: raw.difficultyLevel ?? DifficultyLevel.EASY,
    points: raw.points ?? 0,
    maxAttempts: raw.maxAttempts ?? null,
    description: raw.description ?? '',
    visible: raw.visible !== false,
    releaseDate: raw.releaseDate ?? null,
    expirationDate: raw.expirationDate ?? null,
    solutionExplanation: raw.solutionExplanation ?? '',
    author: raw.author ?? null,
    flags: (raw.flags ?? []).map((flag: any) => ({
      flag: flag.flag ?? '', caseSensitive: flag.caseSensitive !== false, surroundWithTag: !!flag.surroundWithTag, weight: flag.weight ?? 1,
      ...(flag.type === 'REGEX' ? { type: 'REGEX' as const } : {}),
    })),
    hints: [...(raw.hints ?? [])]
      .sort((a: any, b: any) => (a.orderIndex ?? 0) - (b.orderIndex ?? 0))
      .map((hint: any) => ({ id: hint.id, hint: hint.hint ?? '', cost: hint.cost ?? 0, unlockAfterAttempts: hint.unlockAfterAttempts ?? 0 })),
    solveCount: raw.solveCount ?? 0,
    attemptCount: raw.attemptCount ?? 0,
    attachments: raw.attachments ?? [],
    requires: raw.relatedChallengeIds ?? [],
  };
}
