/** Wire format shared with the Android app (see android/.../data/Models.kt). */

export type SessionState = 'running' | 'needs_you' | 'idle';

export interface SessionSummary {
  id: string;
  title: string;
  project: string;
  cwd: string | null;
  branch: string | null;
  updatedAt: number;
  state: SessionState;
  /** Set while another program on this computer (VS Code, a terminal, a background job) has it open. */
  openIn: 'interactive' | 'background' | null;
}

export type Item =
  | { id: string; kind: 'user'; text: string; ts: number }
  | { id: string; kind: 'assistant'; text: string; ts: number }
  | { id: string; kind: 'thinking'; text: string; ts: number }
  | { id: string; kind: 'notice'; text: string; ts: number; tone: 'info' | 'error' }
  | {
      id: string;
      kind: 'tool';
      ts: number;
      name: string;
      title: string;
      input: string;
      output: string;
      status: 'running' | 'ok' | 'error';
    };

export interface Question {
  question: string;
  header: string;
  multiSelect: boolean;
  options: { label: string; description: string }[];
}

export interface PendingRequest {
  id: string;
  kind: 'permission' | 'question' | 'plan';
  tool: string;
  title: string;
  /** Why it is being asked, when Claude Code gives a reason. */
  reason: string | null;
  /** The command, diff, or plan being approved, as plain text or markdown. */
  detail: string;
  /** What "always allow" would grant, one grant per line; null hides that choice. */
  alwaysLabel: string | null;
  questions: Question[];
}

export interface SessionDetail {
  session: SessionSummary;
  items: Item[];
  hasMore: boolean;
  pending: PendingRequest[];
  /** Text of the reply being written right now. */
  partial: string;
  mode: string | null;
  model: string | null;
}

export type ServerEvent =
  | { type: 'sessions_changed' }
  | { type: 'session'; sessionId: string; state: SessionState; mode: string | null; model: string | null }
  | { type: 'items'; sessionId: string; items: Item[] }
  | { type: 'partial'; sessionId: string; offset: number; text: string }
  | { type: 'pending'; sessionId: string; pending: PendingRequest[] }
  | {
      type: 'attention';
      sessionId: string;
      reason: 'needs_you' | 'finished' | 'failed';
      title: string;
      body: string;
    };

export type RequestDecision =
  | { decision: 'allow' }
  | { decision: 'always' }
  | { decision: 'deny'; message?: string }
  | { decision: 'answer'; answers: Record<string, string> };

export class HttpError extends Error {
  status: number;
  code: string;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}
