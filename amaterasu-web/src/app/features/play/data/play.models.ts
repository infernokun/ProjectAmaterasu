import { ServerAvailability } from '../../admin/servers/availability';

/** Shapes returned by the room, scoreboard and live event endpoints. Dates are ISO strings. */

export type ChallengeState = 'OPEN' | 'LOCKED' | 'EXPIRED';
/** Where a lab's clock is; a lab without one is always OPEN. */
export type LabPhase = 'UPCOMING' | 'OPEN' | 'CLOSED';

/** A question to solve before another opens. */
export interface Requirement {
  id: string;
  title: string;
}

export interface HintView {
  id: string;
  number: number;
  cost: number;
  unlockAfterAttempts: number;
  unlocked: boolean;
  text: string | null;
  usedAt: string | null;
}

export interface AttachmentView {
  name: string;
  fileId: string | null;
  size: number | null;
}

/** A file players download from a lab. */
export interface LabFileView {
  id: string;
  name: string;
  contentType: string | null;
  size: number;
  sha256: string | null;
}

export interface ChallengeView {
  id: string;
  title: string;
  category: string;
  difficulty: string | null;
  points: number;
  author: string | null;
  maxAttempts: number | null;
  solves: number;
  state: ChallengeState;
  releaseDate: string | null;
  expirationDate: string | null;
  /** Markdown. */
  description: string | null;
  /** Files the question names; fileId is set when the lab has the file to download. */
  attachments: AttachmentView[];
  hints: HintView[];
  attempts: number;
  solved: boolean;
  solvedAt: string | null;
  /** Teammates who solved it; with SHARED_SOLVES that solves it for the viewer too. */
  solvedByTeammates: string[];
  /** Questions to solve first; while any are left it is LOCKED and its details are held back. */
  requires?: Requirement[];
  /** FLAG: answered with a flag. CODE: code the lab's checker runs in the player's copy. CHECK: the checker inspects the copy. */
  kind?: QuestionKind;
  language?: string | null;
  /** CODE: what the editor starts with; held back while locked. */
  starterCode?: string | null;
}

export type QuestionKind = 'FLAG' | 'CODE' | 'CHECK';

/** A run the lab's checker judged; it counted as an attempt. */
export interface RunResult {
  passed: boolean;
  message: string;
  output: string;
  durationMs: number;
  answer?: AnswerResult;
}

export type EnvironmentMode = 'NONE' | 'SHARED' | 'PER_TEAM' | 'PER_PLAYER';
/** SEE_TEAMMATES keeps answers per person; SHARED_SOLVES counts one member's solve for the team. */
export type TeamCredit = 'SEE_TEAMMATES' | 'SHARED_SOLVES';

/** The one status every view shows for a lab's environment. */
export type EnvironmentStatus = 'NOT_RUNNING' | 'STARTING' | 'RUNNING' | 'PAUSED' | 'FAILED';

/** One copy of a lab's environment, for the people who run it: the shared one, a team's, the Solo copy or a player's. */
export interface EnvironmentCopy {
  /** 'shared', 'solo', 'team:<teamId>', 'player:<userId>' or an author's 'test:<userId>'; what an action sends as its target. */
  target: string;
  label: string;
  teamId: string | null;
  solo: boolean;
  members: number;
  status: EnvironmentStatus;
  trackerId: string | null;
  tracker: unknown | null;
  /** The server it is deployed on, where Start and Resume go; null when nothing is deployed. */
  server?: string | null;
  serverOnline?: boolean;
  /** Where Start sends it: its server, or where new copies start. */
  startsOn?: string | null;
  /** Its server is offline: a fresh copy can start here instead. */
  freshOn?: string | null;
  /** The player who owns it, in a lab that gives each player their own copy. */
  userId?: string | null;
}

/** One copy waiting for a free place in a lab with a copy per team or player. */
export interface WaitingCopy {
  /** 'team:<id>' or 'player:<userId>'. */
  target: string;
  /** The team's or the player's name. */
  label: string;
  userId: string | null;
  teamId: string | null;
  since: string;
}

/** Whether staff have started the lab: players join it, and get copies, only while it runs. */
export type LabState = 'STOPPED' | 'RUNNING' | 'PAUSED';

/** The lab's open session: from Start to Stop. */
export interface LabSessionSummary {
  id: string;
  number: number;
  startedAt: string | null;
  startedBy: string | null;
  /** How many players joined it. */
  players: number;
}

export type SecurityOnionState = 'loaded' | 'loading' | 'unloading' | 'not_loaded' | 'missing' | 'failed' | 'partial'
  | 'unreachable' | 'no_server' | 'unknown';

/** The lab environment's Security Onion dataset as the node last reported it. */
export interface SecurityOnionStatus {
  dataset: string;
  server: string | null;
  state: SecurityOnionState;
  records: number | null;
  expectedRecords: number | null;
  /** The API's sentence about the state. */
  message: string | null;
  checkedAt: string | null;
}

/** The lab's run state and schedule, for those who run it. */
export interface LabRunView {
  state: LabState;
  changedAt: string | null;
  changedBy: string | null;
  autoRun: boolean;
  opensAt: string | null;
  closesAt: string | null;
  /** Pausing the lab also closes its questions. */
  pauseStopsAnswers: boolean;
  /** Null while the lab is stopped. */
  session: LabSessionSummary | null;
  /** Null when the environment names no dataset; missing from older APIs. */
  securityOnion?: SecurityOnionStatus | null;
  /** The lab-wide action still running: "STARTING", "PAUSING", "RESUMING" or "STOPPING"; null when none is. */
  busy?: string | null;
  /** The same as busy. */
  job?: string | null;
}

/** A lab's environment as the viewer sees it: the shared copy, their team's, or their own. */
export interface EnvironmentView {
  labId: string;
  labName: string;
  labType: string | null;
  mode: EnvironmentMode;
  status: EnvironmentStatus;
  trackerId: string | null;
  /** The copy, as a raw lab tracker; null until one exists. */
  tracker: unknown | null;
  /** Which copy the viewer works in, such as "Red's copy". */
  copyLabel?: string | null;
  /** The viewer runs this lab: an admin, or one of its facilitators. */
  canControl: boolean;
  /** A calm line for players, such as why they have no copy. */
  note: string | null;
  copiesRunning: number;
  /** Every copy, for those who run the lab; empty for players and in the Labs list. */
  copies?: EnvironmentCopy[];
  /** For those who run the lab: the server a new copy starts on, or why none can. */
  startsOn?: string | null;
  cannotStart?: string | null;
  /** For those who run the lab: every server of its kind, each with this environment's fit there. */
  servers?: ServerAvailability[];
  /** PER_TEAM and PER_PLAYER: a team works in its copy, a player without a team in their own. */
  ownedCopies?: boolean;
  /** How many copies run at once; null for no lab limit. */
  copyLimit?: number | null;
  /** The viewer's copy's place in the waiting line, from 1; null when not waiting. */
  linePosition?: number | null;
  lineLength?: number;
  /** For those who run the lab: the waiting line in order. */
  line?: WaitingCopy[];
  labState?: LabState;
  /** When the lab was last started; a new value is a new start. */
  labStartedAt?: string | null;
  /** For those who run the lab; null for players. */
  labRun?: LabRunView | null;
  /** The viewer joined the lab's current session; until then a player sees no copy. */
  joined?: boolean;
  /** For those who run the lab: what one copy needs and about how many more fit now. */
  capacity?: CopyEstimate | null;
  /** For those who run the lab: authors' running test copies ('test:<userId>'), never counted with the copies. */
  testCopies?: EnvironmentCopy[];
}

/** What one copy reserves (GB, cores; null when unknown) and about how many more fit on the servers now. */
export interface CopyEstimate {
  memoryGb: number | null;
  cpuCores: number | null;
  /** The environment's author set the figures, rather than its machines' configuration giving them. */
  declared: boolean;
  /** Null when it cannot be told. */
  moreCopies: number | null;
}

/** One lab in the Labs list, from GET /api/room/cards. */
export interface LabCard {
  id: string;
  name: string;
  summary: string;
  /** The author's labels, in their order. */
  categories?: string[];
  environmentMode: EnvironmentMode;
  environment: EnvironmentView | null;
  questionCount: number;
  playerCount: number;
  points: number;
  solved: number;
  /** The viewer facilitates this lab, or is an admin. */
  canRun: boolean;
  /** The viewer's site-wide team, if any. */
  teamId: string | null;
  teamName: string | null;
}

/** The reply to starting, pausing or stopping a lab's environment. */
export interface EnvironmentActionResult {
  successful: boolean;
  message: string;
  environment: EnvironmentView | null;
}

/** Who solved a question and when, first solve first. */
export interface ChallengeSolve {
  place: number;
  username: string;
  teamName: string | null;
  solvedAt: string;
}

export interface RoomOverview {
  room: {
    id: string; name: string; surroundTag: string | null; creator: string | null; facilitators: string[];
    categories?: string[];
    scenario: string | null; environmentMode: EnvironmentMode; canRun: boolean; teamCredit: TeamCredit;
    /** Staff-only Markdown; the server leaves it out for everyone else. */
    adminScenario?: string | null;
    phase?: LabPhase;
    opensAt?: string | null;
    closesAt?: string | null;
    freezeAt?: string | null;
    /** The viewer sees standings and solves as of freezeAt. */
    frozen?: boolean;
    /** Answers are refused now: the lab is stopped, or paused with its questions. */
    submissionsPaused?: boolean;
    /** Left out for a lab without an environment. */
    labState?: LabState;
    /** Null or 0 is no limit. */
    answersPerMinute?: number | null;
    /** The server's clock when the overview was made, so countdowns can correct for the viewer's. */
    serverTime?: string | null;
  };
  playerCount: number;
  teamCount: number;
  me: { points: number; rank: number; solved: number; teamId: string | null; teamName: string | null };
  challenges: ChallengeView[];
  environment: EnvironmentView | null;
  files: LabFileView[];
}

export interface StandingPoint {
  at: string;
  total: number;
}

export interface PlayerStanding {
  rank: number;
  userId: string;
  username: string;
  teamId: string | null;
  teamName: string | null;
  points: number;
  solves: number;
  hintsUsed: number;
  wrongAttempts: number;
  lastSolveAt: string | null;
  lastHourChange: number;
  solvesByCategory: Record<string, number>;
  history: StandingPoint[];
}

export interface TeamStanding {
  rank: number;
  teamId: string;
  name: string;
  /** Members who played this lab. */
  members: number;
  /** Everyone on the team. */
  teamSize?: number;
  points: number;
  solves: number;
  hintsUsed: number;
  lastSolveAt: string | null;
  lastHourChange: number;
  history: StandingPoint[];
}

export interface RoomStandings {
  roomId: string;
  roomName: string;
  /** When the room was created (ISO); the points chart starts there. */
  openedAt?: string | null;
  players: PlayerStanding[];
  teams: TeamStanding[];
  /** Set when these are the standings as of the scoreboard freeze, not live. */
  frozenAt?: string | null;
}

export type FeedKind = 'SOLVE' | 'HINT' | 'AWARD';

export interface FeedItem {
  kind: FeedKind;
  at: string | null;
  who: string;
  team: string | null;
  text: string;
  detail: string | null;
  points: number;
}

export interface ChallengeHealth {
  id: string;
  title: string;
  solves: number;
  wrongAttempts: number;
  attemptedBy: number;
  hintsUsed: number;
}

export interface PlayerRef {
  userId: string;
  username: string;
  teamName: string | null;
  points: number;
}

export interface RoomLive {
  roomId: string;
  roomName: string;
  playerCount: number;
  teamCount: number;
  solvesRecent: number;
  solvesTotal: number;
  wrongRecent: number;
  topWrong: { title: string; count: number } | null;
  hintsUnlocked: number;
  hintPoints: number;
  feed: FeedItem[];
  challenges: ChallengeHealth[];
  players: PlayerRef[];
}

/** The answer endpoint's reply, reduced to what the room view uses. */
export interface AnswerResult {
  correct: boolean;
  attempts: number;
  joinRoomResponse?: { points?: number };
}

/** A team copy's compose file, as GET /lab-tracker/settings returns it. */
export interface LabFiles {
  yml: string;
  json: { services?: Record<string, { image?: string; volumes?: (string | { source?: string; target?: string })[] }> } | null;
}

/** A challenge that uses a lab, from GET /api/ctf-entity/by-lab/{labId}. Never carries flags. */
export interface LabChallenge {
  id: string;
  question?: string | null;
  title?: string | null;
  roomId: string;
  roomName?: string | null;
  category?: string | null;
  points?: number | null;
  /** Whether the caller solved it. */
  solved?: boolean | null;
}

/** How to log in to a lab copy's VMs. Only the owning team and admins can read it. */
export interface LabAccess {
  username: string | null;
  password: string | null;
  /** The bastion's LAN address, null until its guest agent reports it. */
  address: string | null;
  /** The bastion's SSH port (22 on most VMs, the published port on a Docker copy). */
  port?: number | null;
  labSubnet: string | null;
  bastion: string | null;
  /** The caller's own login on the copy rather than its shared one. */
  personal?: boolean;
}
