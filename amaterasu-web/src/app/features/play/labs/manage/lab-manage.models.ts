/** Shapes from /api/room/{labId}/teams and /api/room/{labId}/manage. Dates are ISO strings. */
import { EnvironmentCopy, EnvironmentMode, EnvironmentStatus, TeamCredit } from '../../data/play.models';

/** Whose teams count in a lab: the site teams, none (everyone solo) or the lab's own. */
export type TeamMode = 'SITE' | 'NONE' | 'LAB';

export interface LabTeamMember {
  userId: string;
  username: string;
  displayName: string | null;
}

export interface LabTeamView {
  id: string;
  name: string;
  description: string | null;
  members: LabTeamMember[];
  /** The team's copy of a per-team environment; null when the lab has none. */
  copyStatus: EnvironmentStatus | null;
}

export interface LabTeamsView {
  roomId: string;
  roomName: string;
  teamMode: TeamMode;
  teamCredit: TeamCredit;
  environmentMode: EnvironmentMode;
  /** The lab's own teams, kept while another mode is picked. */
  labTeams: LabTeamView[];
  siteTeams: LabTeamView[];
}

/** Someone who can be put on a lab team. */
export interface TeamCandidate {
  userId: string;
  username: string;
  displayName: string | null;
  role: string | null;
  siteTeamName: string | null;
  labTeamId: string | null;
  labTeamName: string | null;
  /** Has answered or unlocked a hint in this lab. */
  played: boolean;
}

export interface TimeBucket {
  at: string;
  solves: number;
  attempts: number;
}

export interface QuestionRate {
  id: string;
  title: string;
  points: number;
  solves: number;
  attemptedBy: number;
  attempts: number;
  /** Percent of the lab's players who solved it. */
  solveRate: number;
  hintsUsed: number;
}

export interface ManageOverview {
  roomId: string;
  roomName: string;
  teamMode: TeamMode;
  teamCredit: TeamCredit;
  environmentMode: EnvironmentMode;
  players: number;
  /** Did something in the last 15 minutes. */
  activePlayers: number;
  teams: number;
  questions: number;
  solves: number;
  attempts: number;
  wrongAttempts: number;
  nearMisses: number;
  hintsUsed: number;
  hintPoints: number;
  firstActivityAt: string | null;
  bucketMinutes: number;
  solvesOverTime: TimeBucket[];
  questionRates: QuestionRate[];
  copies: EnvironmentCopy[];
}

export interface NearMissView {
  flagId: string | null;
  flag: string;
  reasons: string[];
}

export interface Submission {
  /** "answerId:index"; what credit and accept take. */
  id: string;
  answerId: string;
  index: number;
  userId: string;
  username: string;
  teamId: string | null;
  teamName: string | null;
  questionId: string;
  questionTitle: string;
  questionPoints: number;
  flag: string | null;
  at: string | null;
  correct: boolean;
  /** Who gave credit for this attempt. */
  creditedBy: string | null;
  /** The player has the question now, however they got it. */
  questionSolved: boolean;
  nearMiss: NearMissView | null;
  /** FLAG, CODE or CHECK. Code attempts keep the code that ran; code and check attempts keep the checker's message and output. */
  kind?: 'FLAG' | 'CODE' | 'CHECK';
  code?: string | null;
  message?: string | null;
  output?: string | null;
}

export interface SubmissionPage {
  items: Submission[];
  page: number;
  size: number;
  total: number;
  nearMisses: number;
}

export type SubmissionResult = 'all' | 'correct' | 'wrong' | 'near';

export interface SubmissionQuery {
  userId?: string | null;
  teamId?: string | null;
  questionId?: string | null;
  result?: SubmissionResult;
  page?: number;
  size?: number;
}

export interface PlayerRow {
  userId: string;
  username: string;
  displayName: string | null;
  teamId: string | null;
  teamName: string | null;
  points: number;
  solves: number;
  attempts: number;
  wrongAttempts: number;
  hintsUsed: number;
  hintPoints: number;
  firstActivityAt: string | null;
  lastActivityAt: string | null;
  /** KICKED (removed) and BANNED players are out of the lab until staff let them back in. */
  status?: PlayerStatus;
}

/** A player's place in a lab: in it, removed, or banned. */
export type PlayerStatus = 'JOINED' | 'KICKED' | 'BANNED';

export interface TeamRow {
  teamId: string;
  name: string;
  members: string[];
  /** Points scored for the team plus awards to the team as a whole. */
  points: number;
  awardPoints: number;
  solves: number;
  attempts: number;
  hintsUsed: number;
}

export interface ManagePlayers {
  players: PlayerRow[];
  teams: TeamRow[];
}

export interface QuestionProgress {
  questionId: string;
  title: string;
  points: number;
  solved: boolean;
  solvedAt: string | null;
  score: number;
  attempts: number;
  hintsUsed: number;
  hintPoints: number;
  creditedBy: string | null;
  /** Who solved it for a shared-solves team. */
  solvedByTeammate: string | null;
  /** The question's attempt limit plus extra attempts staff gave; null without a limit. */
  attemptLimit?: number | null;
  extraAttempts?: number;
  /** Out of attempts and not solved. */
  lockedOut?: boolean;
}

/** The copy a player works in, and who else does. */
export interface PlayerCopy {
  target: string;
  label: string;
  status: EnvironmentStatus;
  /** Something is deployed, so it can be rebuilt. */
  deployed: boolean;
  server: string | null;
  /** Other accounts that use it; otherNames names some of them. */
  others: number;
  otherNames: string[];
}

export interface PointsHistoryEntry {
  timestamp: string;
  totalPoints: number;
  pointsChange: number;
  reason: string;
  awardedBy: string | null;
  kind: 'AWARD' | 'CREDIT' | 'RESET' | null;
}

export interface PlayerDetail {
  player: PlayerRow;
  questions: QuestionProgress[];
  submissions: Submission[];
  history: PointsHistoryEntry[];
  /** Null in a lab without an environment. */
  copy?: PlayerCopy | null;
}

export interface WrongAnswer {
  answer: string;
  count: number;
  players: number;
  nearMiss: NearMissView | null;
}

export interface QuestionStats {
  id: string;
  title: string;
  category: string | null;
  points: number;
  attempts: number;
  attemptedBy: number;
  solves: number;
  solveRate: number;
  hintsUsed: number;
  nearMisses: number;
  wrongAnswers: WrongAnswer[];
}

export type ActivityKind = 'FIRST_ACTIVITY' | 'HINT' | 'SOLVE' | 'CREDIT' | 'AWARD' | 'TEAM_AWARD' | 'RESET' | 'ACCEPTED_ANSWER'
  | 'TEAMS' | 'ENVIRONMENT' | 'PLAYER';

export interface ActivityItem {
  kind: ActivityKind;
  at: string | null;
  who: string | null;
  team: string | null;
  text: string;
  detail: string | null;
  points: number | null;
}

export interface Credited {
  userId: string;
  username: string;
  questionId: string;
  points: number;
  /** Set when the solve also counts for the player's team. */
  team: string | null;
}

export interface Accepted {
  flagId: string;
  flag: string;
  credited: Credited[];
  skipped: string[];
}

export interface ResetResult {
  userId: string;
  username: string;
  questionId: string | null;
  questionsReset: number;
  pointsChange: number;
}

export interface AttemptsGiven {
  userId: string;
  username: string;
  questionId: string;
  extra: number;
  attempts: number;
  limit: number;
  wasLockedOut: boolean;
}

export interface StartedOver {
  reset: ResetResult;
  /** The copy that was rebuilt, when asked; rebuilt is null when no rebuild was asked for. */
  copy: string | null;
  rebuilt: boolean | null;
  rebuildMessage: string | null;
  /** What happened to the player's own login on their copy, or null when they had none. */
  login?: string | null;
}

export interface StatusChanged {
  userId: string;
  username: string;
  status: PlayerStatus;
  before: string;
}

/** A lab's live controls, from GET /manage/controls. Times are ISO instants. */
export interface LabControls {
  rules: { opensAt: string | null; closesAt: string | null; freezeAt: string | null; answersPerMinute: number | null };
  /** Answers are refused now: the lab is stopped, or paused with its questions. */
  answersClosed: boolean;
  /** Null for a lab without an environment. */
  labState: 'STOPPED' | 'RUNNING' | 'PAUSED' | null;
  pauseStopsAnswers: boolean;
}

/** One player in a session: their team when they joined, and their standing when it ended (now, for the open one). */
export interface LabSessionPlayer {
  userId: string;
  username: string;
  teamId: string | null;
  teamName: string | null;
  joinedAt: string | null;
  points: number;
  solved: number;
}

/** One Start to Stop of a lab, from GET /manage/sessions. */
export interface LabSession {
  id: string;
  number: number;
  startedAt: string | null;
  startedBy: string | null;
  /** Null while it runs. */
  endedAt: string | null;
  endedBy: string | null;
  endReason: 'MANUAL' | 'SCHEDULE' | null;
  durationSeconds: number;
  pausedSeconds: number;
  pauses: number;
  paused: boolean;
  players: LabSessionPlayer[];
}

export interface ResetAllResult {
  players: number;
  answers: number;
  teamAwards: number;
}
