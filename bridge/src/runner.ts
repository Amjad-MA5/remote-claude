import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import type {
  Options,
  PermissionMode,
  PermissionResult,
  PermissionUpdate,
  Query,
  SDKMessage,
  SDKUserMessage,
} from '@anthropic-ai/claude-agent-sdk';
import { childEnv, claudeBinary } from './live.ts';
import { applyMessage, clip, toolDetail, toolTitle, type RawMessage } from './transcript.ts';
import type { Item, PendingRequest, Question, RequestDecision, SessionState } from './types.ts';
import { HttpError } from './types.ts';

export type QueryFn = (params: { prompt: AsyncIterable<SDKUserMessage>; options: Options }) => Query;

export interface RunnerEvents {
  state(runner: Runner): void;
  items(runner: Runner, items: Item[]): void;
  partial(runner: Runner, offset: number, text: string): void;
  pending(runner: Runner): void;
  finished(runner: Runner, outcome: { kind: 'done' | 'stopped' } | { kind: 'failed'; error: string }): void;
  /** The process is gone; the session stays on disk. */
  closed(runner: Runner): void;
  spawned(pid: number): void;
  exited(pid: number): void;
}

interface Waiting {
  request: PendingRequest;
  input: Record<string, unknown>;
  suggestions: PermissionUpdate[];
  settle(result: PermissionResult): void;
}

/** Modes a phone may pick. Skipping every check is left to the computer itself. */
export const MODES = ['default', 'acceptEdits', 'plan', 'auto'] as const;
export type Mode = (typeof MODES)[number];

const SCOPES: Record<PermissionUpdate['destination'], string> = {
  session: 'for this session',
  cliArg: 'for this session',
  localSettings: 'in this project',
  projectSettings: 'in this project, for everyone who uses it',
  userSettings: 'in every project',
};

/** Nobody should approve what they can't see, so this is far more than history items get. */
const MAX_APPROVAL = 60_000;
/** A standing grant longer than this can't be shown in full beside the buttons, so it isn't offered. */
const MAX_GRANT = 400;

/** Says what "always allow" would really grant and for how long, one line per grant. */
export function describeSuggestions(suggestions: PermissionUpdate[]): string | null {
  const lines = suggestions.map((s) => {
    const scope = SCOPES[s.destination];
    switch (s.type) {
      case 'addRules':
      case 'replaceRules':
      case 'removeRules': {
        const rules = s.rules.map((r) => (r.ruleContent ? `${r.toolName}: ${r.ruleContent}` : `Any use of ${r.toolName}`)).join(', ');
        return s.type === 'addRules' && s.behavior === 'allow' ? `${rules} (${scope})` : `Changes the rules for ${rules} (${scope})`;
      }
      case 'setMode':
        return s.mode === 'acceptEdits' ? `All file edits (${scope})` : `Switches to ${s.mode} mode (${scope})`;
      case 'addDirectories':
        return `Files in ${s.directories.join(', ')} (${scope})`;
      case 'removeDirectories':
        return `Removes access to ${s.directories.join(', ')} (${scope})`;
    }
  });
  const text = lines.join('\n');
  return text.length > 0 && text.length <= MAX_GRANT ? text : null;
}

/** One Claude Code process that this bridge started, holding one session. */
export class Runner {
  readonly id: string;
  readonly cwd: string;
  readonly items = new Map<string, Item>();
  state: SessionState = 'running';
  partial = '';
  mode: string | null = null;
  model: string | null = null;
  backgroundTasks = 0;
  /** Size of the transcript after our last turn, to notice when something else has added to it. */
  settledSize: number | null = null;
  closed = false;

  #query: Query;
  #events: RunnerEvents;
  #waiting = new Map<string, Waiting>();
  #inbox: SDKUserMessage[] = [];
  #wake: (() => void) | null = null;
  #stderr = '';

  constructor(
    queryFn: QueryFn,
    events: RunnerEvents,
    start: { id: string; cwd: string; resume: boolean; mode?: Mode; title?: string },
  ) {
    this.id = start.id;
    this.cwd = start.cwd;
    this.mode = start.mode ?? null;
    this.#events = events;
    this.#query = queryFn({
      prompt: this.#input(),
      options: {
        cwd: start.cwd,
        ...(start.resume ? { resume: start.id } : { sessionId: start.id }),
        ...(start.mode ? { permissionMode: start.mode as PermissionMode } : {}),
        env: childEnv(),
        pathToClaudeCodeExecutable: claudeBinary(),
        systemPrompt: { type: 'preset', preset: 'claude_code' },
        includePartialMessages: true,
        canUseTool: (tool, input, options) => this.#ask(tool, input, options),
        spawnClaudeCodeProcess: ({ command, args, cwd, env, signal }) => {
          const child = spawn(command, args, {
            cwd,
            env: env as NodeJS.ProcessEnv,
            signal,
            stdio: ['pipe', 'pipe', 'pipe'],
            windowsHide: true,
          });
          child.stderr.on('data', (d: Buffer) => {
            this.#stderr = (this.#stderr + d.toString()).slice(-2_000);
          });
          const { pid } = child;
          if (pid) {
            events.spawned(pid);
            child.once('exit', () => events.exited(pid));
          }
          return child;
        },
      },
    });
    void this.#consume();
  }

  get pending(): PendingRequest[] {
    return [...this.#waiting.values()].map((w) => w.request);
  }

  get busy(): boolean {
    return this.state !== 'idle' || this.backgroundTasks > 0;
  }

  send(text: string, uuid: string): void {
    if (this.closed) throw new HttpError(409, 'closed', 'This session just closed. Send that again.');
    this.#inbox.push({
      type: 'user',
      uuid: uuid as SDKUserMessage['uuid'],
      parent_tool_use_id: null,
      message: { role: 'user', content: text },
    });
    this.#wake?.();
    this.#emit(applyMessage(this.items, { type: 'user', uuid, message: { content: text } }));
    this.#refreshState(true);
  }

  async interrupt(): Promise<void> {
    for (const w of [...this.#waiting.values()]) {
      w.settle({ behavior: 'deny', message: 'Stopped from the phone.', interrupt: true });
    }
    await this.#query.interrupt();
  }

  async setMode(mode: Mode): Promise<void> {
    await this.#query.setPermissionMode(mode as PermissionMode);
    this.mode = mode;
    this.#events.state(this);
  }

  answer(requestId: string, decision: RequestDecision): void {
    const w = this.#waiting.get(requestId);
    if (!w) throw new HttpError(410, 'already_answered', 'That request was already answered.');
    switch (decision.decision) {
      case 'allow':
      case 'always': {
        if (w.request.kind === 'question') throw new HttpError(400, 'bad_request', 'Questions need an answer.');
        const always = decision.decision === 'always' && w.request.alwaysLabel !== null;
        w.settle({
          behavior: 'allow',
          updatedInput: w.input,
          ...(always ? { updatedPermissions: w.suggestions } : {}),
        });
        break;
      }
      case 'answer':
        if (w.request.kind !== 'question') throw new HttpError(400, 'bad_request', 'That request is not a question.');
        w.settle({ behavior: 'allow', updatedInput: { ...w.input, answers: decision.answers } });
        break;
      case 'deny':
        w.settle({
          behavior: 'deny',
          message: decision.message?.trim()
            ? `The user said no and told you: ${decision.message.trim()}`
            : 'The user said no to this action.',
        });
        break;
      default:
        throw new HttpError(400, 'bad_request', 'Unknown decision.');
    }
  }

  close(): void {
    if (this.closed) return;
    this.#shutdown();
    this.#query.close();
  }

  // ── internals ────────────────────────────────────────────────────────────

  async *#input(): AsyncGenerator<SDKUserMessage> {
    while (!this.closed) {
      const next = this.#inbox.shift();
      if (next) yield next;
      else await new Promise<void>((resolve) => (this.#wake = resolve));
    }
  }

  async #consume(): Promise<void> {
    let failure: string | null = null;
    try {
      for await (const message of this.#query) this.#handle(message);
      if (!this.closed && this.state !== 'idle') failure = 'Claude Code exited before finishing.';
    } catch (error) {
      if (!this.closed) failure = error instanceof Error ? error.message : String(error);
    }
    if (failure) {
      const detail = this.#stderr.trim();
      this.#fail(detail && !failure.includes(detail) ? `${failure}\n${detail}` : failure);
    }
    this.#shutdown();
  }

  #shutdown(): void {
    if (this.closed) return;
    this.closed = true;
    this.#wake?.();
    for (const w of [...this.#waiting.values()]) w.settle({ behavior: 'deny', message: 'The session was closed.' });
    this.state = 'idle';
    this.#events.closed(this);
  }

  #handle(message: SDKMessage): void {
    switch (message.type) {
      case 'stream_event': {
        if (message.parent_tool_use_id) return;
        const event = message.event;
        if (event.type === 'message_start') this.#setPartial('');
        else if (event.type === 'content_block_delta' && event.delta.type === 'text_delta') {
          const offset = this.partial.length;
          this.partial += event.delta.text;
          this.#events.partial(this, offset, event.delta.text);
        }
        return;
      }
      case 'assistant':
      case 'user': {
        const changed = applyMessage(this.items, message as RawMessage);
        if (changed.some((i) => i.kind === 'assistant')) this.partial = '';
        this.#emit(changed);
        return;
      }
      case 'system':
        this.#handleSystem(message);
        return;
      case 'result': {
        this.#setPartial('');
        const error =
          message.subtype === 'success'
            ? message.is_error
              ? message.result || 'Something went wrong.'
              : null
            : message.errors.join('\n') || 'Something went wrong.';
        const interrupted = message.terminal_reason?.startsWith('aborted') ?? false;
        if ((message.queued_turn_count ?? 0) > 0) return;
        this.#refreshState(false);
        if (interrupted) this.#events.finished(this, { kind: 'stopped' });
        else if (error) this.#fail(error);
        else this.#events.finished(this, { kind: 'done' });
        return;
      }
    }
  }

  #handleSystem(message: Extract<SDKMessage, { type: 'system' }>): void {
    switch (message.subtype) {
      case 'init':
        this.mode = message.permissionMode;
        this.model = message.model;
        this.#refreshState(true);
        this.#events.state(this);
        break;
      case 'status':
        if (message.permissionMode && message.permissionMode !== this.mode) {
          this.mode = message.permissionMode;
          this.#events.state(this);
        }
        break;
      case 'compact_boundary':
        this.#emit([
          this.#notice('info', 'Earlier messages were summarized to free up space.', message.uuid),
        ]);
        break;
      case 'background_tasks_changed':
        this.backgroundTasks = message.tasks.filter((t) => !t.ambient).length;
        break;
    }
  }

  #ask: NonNullable<Options['canUseTool']> = (tool, input, options) =>
    new Promise<PermissionResult>((resolve) => {
      const id = randomUUID();
      const kind = tool === 'AskUserQuestion' ? 'question' : tool === 'ExitPlanMode' ? 'plan' : 'permission';
      const suggestions = options.suggestions ?? [];
      const request: PendingRequest = {
        id,
        kind,
        tool,
        title: clip(options.title ?? toolTitle(tool, input), 300),
        reason: options.decisionReason ?? (options.blockedPath ? `Affects ${options.blockedPath}` : null),
        detail: toolDetail(tool, input, MAX_APPROVAL),
        alwaysLabel: options.suppressAlwaysAllowRule || kind !== 'permission' ? null : describeSuggestions(suggestions),
        questions: kind === 'question' ? readQuestions(input) : [],
      };
      const settle = (result: PermissionResult) => {
        if (!this.#waiting.delete(id)) return;
        options.signal.removeEventListener('abort', abort);
        resolve(result);
        this.#refreshState(true);
        this.#events.pending(this);
      };
      const abort = () => settle({ behavior: 'deny', message: 'Cancelled.' });
      this.#waiting.set(id, { request, input, suggestions, settle });
      options.signal.addEventListener('abort', abort, { once: true });
      this.#refreshState(true);
      this.#events.pending(this);
    });

  #refreshState(active: boolean): void {
    const next: SessionState = this.#waiting.size > 0 ? 'needs_you' : active ? 'running' : 'idle';
    if (next === this.state || this.closed) return;
    this.state = next;
    this.#events.state(this);
  }

  #setPartial(text: string): void {
    if (this.partial === text) return;
    this.partial = text;
    this.#events.partial(this, 0, text);
  }

  #emit(items: Item[]): void {
    if (items.length > 0) this.#events.items(this, items);
  }

  #notice(tone: 'info' | 'error', text: string, id: string = randomUUID()): Item {
    const item: Item = { id, kind: 'notice', tone, text: clip(text, 2_000), ts: Date.now() };
    this.items.set(item.id, item);
    return item;
  }

  #fail(error: string): void {
    this.#emit([this.#notice('error', error)]);
    this.#events.finished(this, { kind: 'failed', error });
  }
}

function readQuestions(input: Record<string, unknown>): Question[] {
  if (!Array.isArray(input.questions)) return [];
  return input.questions.map((q: any) => ({
    question: String(q?.question ?? ''),
    header: String(q?.header ?? ''),
    multiSelect: q?.multiSelect === true,
    options: Array.isArray(q?.options)
      ? q.options.map((o: any) => ({ label: String(o?.label ?? ''), description: String(o?.description ?? '') }))
      : [],
  }));
}
