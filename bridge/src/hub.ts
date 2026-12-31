import { randomUUID } from 'node:crypto';
import { existsSync, statSync } from 'node:fs';
import { open, readdir } from 'node:fs/promises';
import { homedir } from 'node:os';
import { isAbsolute, join } from 'node:path';
import * as sdk from '@anthropic-ai/claude-agent-sdk';
import type { SDKSessionInfo } from '@anthropic-ai/claude-agent-sdk';
import { listLive, type LiveSession } from './live.ts';
import { MODES, Runner, type Mode, type QueryFn } from './runner.ts';
import { applyMessage, settleTools, type RawMessage } from './transcript.ts';
import type { Item, RequestDecision, ServerEvent, SessionDetail, SessionState, SessionSummary } from './types.ts';
import { HttpError } from './types.ts';

/** What the hub needs from the outside world; tests swap in fakes. */
export interface Backend {
  query: QueryFn;
  listSessions(options: { limit: number }): Promise<SDKSessionInfo[]>;
  getSessionInfo(id: string): Promise<SDKSessionInfo | undefined>;
  getSessionMessages(id: string, options: { dir?: string; includeSystemMessages: boolean }): Promise<RawMessage[]>;
  forkSession(id: string, options: { dir?: string; title?: string }): Promise<{ sessionId: string }>;
  listLive(): Promise<LiveSession[]>;
}

export const realBackend: Backend = {
  query: sdk.query as QueryFn,
  listSessions: (o) => sdk.listSessions(o),
  getSessionInfo: (id) => sdk.getSessionInfo(id),
  getSessionMessages: (id, o) => sdk.getSessionMessages(id, o) as unknown as Promise<RawMessage[]>,
  forkSession: (id, o) => sdk.forkSession(id, o),
  listLive,
};

export type SendStrategy = 'copy' | 'takeover';

const LIST_LIMIT = 100;
const LIVE_POLL_MS = 4_000;
const WATCH_POLL_MS = 1_500;
/** An idle process is closed after this, so the session is free to be opened on the computer again. */
const IDLE_CLOSE_MS = 3 * 60_000;

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function requireUuid(value: unknown): string {
  if (typeof value !== 'string' || !UUID.test(value)) throw new HttpError(400, 'bad_request', 'Not a valid id.');
  return value;
}

export function requireMode(value: unknown): Mode {
  if (!MODES.includes(value as Mode)) throw new HttpError(400, 'bad_request', 'Unknown permission mode.');
  return value as Mode;
}

const projectName = (cwd: string | null): string => cwd?.split(/[\\/]/).filter(Boolean).pop() ?? 'Unknown folder';

const liveState = (l: LiveSession | undefined): SessionState =>
  l?.status === 'busy' ? 'running' : l?.status === 'waiting' ? 'needs_you' : 'idle';

/** Reads the working directory from the end of a transcript, for sessions whose summary lacks one. */
async function cwdFromTranscript(sessionId: string): Promise<string | null> {
  const root = join(process.env.CLAUDE_CONFIG_DIR ?? join(homedir(), '.claude'), 'projects');
  for (const dir of await readdir(root).catch(() => [])) {
    const file = join(root, dir, `${sessionId}.jsonl`);
    if (!existsSync(file)) continue;
    const handle = await open(file);
    try {
      const { size } = await handle.stat();
      // Single lines can hold whole images, so look back further if the last stretch has no match.
      for (const span of [256 * 1024, 8 * 1024 * 1024]) {
        const length = Math.min(size, span);
        const { buffer } = await handle.read(Buffer.alloc(length), 0, length, size - length);
        const last = [...buffer.toString('utf8').matchAll(/"cwd":("(?:[^"\\]|\\.)*")/g)].pop();
        if (last) return JSON.parse(last[1]) as string;
      }
    } finally {
      await handle.close();
    }
  }
  return null;
}

export class Hub {
  #backend: Backend;
  #broadcast: (event: ServerEvent) => void;
  #runners = new Map<string, Runner>();
  /** Every process we started, so our own sessions never count as "open elsewhere". */
  #ownPids = new Set<number>();
  #live = new Map<string, LiveSession>();
  #liveAt = 0;
  #cwds = new Map<string, string | null>();
  #titles = new Map<string, string>();
  #idleTimers = new Map<string, NodeJS.Timeout>();
  #liveTimer: NodeJS.Timeout | null = null;
  #watches = new Map<string, { stop(): void }>();
  #sending = new Set<string>();
  /** Sessions the user chose to continue here although a window (this pid) still has them open. */
  #takenOver = new Map<string, number>();

  constructor(broadcast: (event: ServerEvent) => void, backend: Backend = realBackend) {
    this.#broadcast = broadcast;
    this.#backend = backend;
  }

  // ── reading ──────────────────────────────────────────────────────────────

  async list(): Promise<SessionSummary[]> {
    const [infos] = await Promise.all([
      this.#backend.listSessions({ limit: LIST_LIMIT }),
      this.#refreshLive(LIVE_POLL_MS).catch(logLiveError),
    ]);
    const rows = await Promise.all(infos.filter((i) => !i.archived).map((i) => this.#summary(i)));
    // A session started seconds ago may not have reached the disk yet.
    for (const r of this.#runners.values()) {
      if (!rows.some((row) => row.id === r.id)) rows.unshift(this.#unsavedSummary(r));
    }
    return rows;
  }

  async detail(id: string, limit: number): Promise<SessionDetail> {
    const info = await this.#backend.getSessionInfo(id);
    const runner = this.#runners.get(id);
    if (!info && !runner) throw new HttpError(404, 'not_found', 'That session no longer exists on this computer.');
    const session = info ? await this.#summary(info) : this.#unsavedSummary(runner!);
    let items = info ? await this.#readItems(id, session.cwd) : [];
    if (runner) items = mergeItems(items, runner.items);
    else if (session.state === 'idle') items = settleTools(items);
    return {
      session,
      items: items.slice(-limit),
      hasMore: items.length > limit,
      pending: runner?.pending ?? [],
      partial: runner?.partial ?? '',
      mode: runner?.mode ?? null,
      model: runner?.model ?? null,
    };
  }

  /** Folders that already have sessions, most recent first. */
  async projects(): Promise<{ cwd: string; name: string }[]> {
    const seen = new Map<string, { cwd: string; name: string }>();
    for (const s of await this.list()) {
      if (!s.cwd || !existsSync(s.cwd)) continue;
      const key = process.platform === 'win32' ? s.cwd.toLowerCase() : s.cwd;
      if (!seen.has(key)) seen.set(key, { cwd: s.cwd, name: s.project });
    }
    return [...seen.values()];
  }

  // ── acting ───────────────────────────────────────────────────────────────

  create(cwd: string, text: string, messageId: string, mode?: Mode): string {
    if (!isAbsolute(cwd) || !existsSync(cwd) || !statSync(cwd).isDirectory()) {
      throw new HttpError(400, 'no_folder', `There is no folder at ${cwd} on this computer.`);
    }
    const runner = this.#start({ id: randomUUID(), cwd, resume: false, mode });
    this.#titles.set(runner.id, text.trim().split('\n', 1)[0].slice(0, 80));
    runner.send(text, messageId);
    this.#broadcast({ type: 'sessions_changed' });
    return runner.id;
  }

  /** Sends a prompt and returns the id of the session that got it, which differs for a copy. */
  async send(id: string, text: string, messageId: string, strategy?: SendStrategy): Promise<string> {
    // Two quick sends must not both decide to start a process for the same session.
    if (this.#sending.has(id)) throw new HttpError(409, 'busy', 'Still delivering your last message. Try again in a moment.');
    this.#sending.add(id);
    try {
      return await this.#send(id, text, messageId, strategy);
    } finally {
      this.#sending.delete(id);
    }
  }

  async #send(id: string, text: string, messageId: string, strategy?: SendStrategy): Promise<string> {
    const current = this.#runners.get(id);
    if (current?.busy) {
      current.send(text, messageId);
      return id;
    }

    const info = await this.#backend.getSessionInfo(id);
    if (!info && !current) throw new HttpError(404, 'not_found', 'That session no longer exists on this computer.');

    // Without this check a prompt could collide with an open window, so a failure here stops the send.
    await this.#refreshLive(0).catch((error) => {
      logLiveError(error);
      throw new HttpError(503, 'live_check_failed', 'Could not check whether this session is open on your computer. Try again.');
    });
    const elsewhere = this.#live.get(id);
    let target = id;
    if (elsewhere && !(elsewhere.status === 'idle' && this.#takenOver.get(id) === elsewhere.pid)) {
      const takeoverOk = elsewhere.kind === 'interactive' && elsewhere.status === 'idle';
      if (strategy === 'copy') {
        target = (await this.#backend.forkSession(id, { title: `${info?.summary ?? 'Session'} (phone)` })).sessionId;
      } else if (strategy === 'takeover' && takeoverOk) {
        this.#takenOver.set(id, elsewhere.pid);
      } else {
        throw new HttpError(
          409,
          takeoverOk ? 'open_elsewhere' : 'busy_elsewhere',
          takeoverOk
            ? 'This session is open in another window on your computer.'
            : 'This session is working in another window on your computer.',
        );
      }
    }

    if (current && target === id) {
      // Something else may have added to the conversation while our process sat idle.
      if (current.settledSize === null || current.settledSize === info?.fileSize) {
        current.send(text, messageId);
        return id;
      }
      current.close();
    }

    const cwd = current?.cwd ?? (info ? await this.#cwd(info) : null);
    if (!cwd || !existsSync(cwd)) {
      throw new HttpError(409, 'no_folder', `This session's folder is gone${cwd ? `: ${cwd}` : ''}.`);
    }
    const runner = this.#start({ id: target, cwd, resume: true });
    runner.send(text, messageId);
    this.#broadcast({ type: 'sessions_changed' });
    return target;
  }

  async interrupt(id: string): Promise<void> {
    await this.#runner(id).interrupt();
  }

  async setMode(id: string, mode: Mode): Promise<void> {
    await this.#runner(id).setMode(mode);
  }

  answer(id: string, requestId: string, decision: RequestDecision): void {
    this.#runner(id).answer(requestId, decision);
  }

  /** Only poll for outside activity while a phone is listening. */
  setAudience(present: boolean): void {
    if (present && !this.#liveTimer) {
      const tick = async () => {
        await this.#refreshLive(0).catch(logLiveError);
        if (this.#liveTimer) this.#liveTimer = setTimeout(tick, LIVE_POLL_MS);
      };
      this.#liveTimer = setTimeout(tick, 0);
    } else if (!present && this.#liveTimer) {
      clearTimeout(this.#liveTimer);
      this.#liveTimer = null;
    }
  }

  /** Follows the transcripts of the sessions phones are looking at, for work done outside the bridge. */
  setWatched(ids: Set<string>): void {
    for (const [id, watch] of this.#watches) {
      if (!ids.has(id)) {
        watch.stop();
        this.#watches.delete(id);
      }
    }
    for (const id of ids) if (!this.#watches.has(id)) this.#watches.set(id, this.#follow(id));
  }

  close(): void {
    this.setAudience(false);
    this.setWatched(new Set());
    for (const r of [...this.#runners.values()]) r.close();
  }

  // ── internals ────────────────────────────────────────────────────────────

  #runner(id: string): Runner {
    const runner = this.#runners.get(id);
    if (!runner) throw new HttpError(409, 'not_running', 'This session is not running from your phone.');
    return runner;
  }

  #start(start: { id: string; cwd: string; resume: boolean; mode?: Mode }): Runner {
    const runner = new Runner(
      this.#backend.query,
      {
        spawned: (pid) => this.#ownPids.add(pid),
        // Forget it a little later: a listing that is under way may still include it.
        exited: (pid) => setTimeout(() => this.#ownPids.delete(pid), 15_000).unref(),
        state: (r) => {
          this.#scheduleClose(r);
          this.#broadcast({ type: 'session', sessionId: r.id, state: r.state, mode: r.mode, model: r.model });
        },
        items: (r, items) => this.#broadcast({ type: 'items', sessionId: r.id, items }),
        partial: (r, offset, text) => this.#broadcast({ type: 'partial', sessionId: r.id, offset, text }),
        pending: (r) => {
          this.#broadcast({ type: 'pending', sessionId: r.id, pending: r.pending });
          const latest = r.pending.at(-1);
          if (latest) void this.#attention(r.id, 'needs_you', latest.title);
        },
        finished: (r, outcome) => {
          if (outcome.kind === 'failed') void this.#attention(r.id, 'failed', outcome.error);
          else if (outcome.kind === 'done') {
            const last = [...r.items.values()].findLast((i) => i.kind === 'assistant');
            void this.#attention(r.id, 'finished', last?.kind === 'assistant' ? last.text : 'Finished.');
          }
          void this.#rememberSize(r);
        },
        closed: (r) => {
          if (this.#runners.get(r.id) === r) this.#runners.delete(r.id);
          clearTimeout(this.#idleTimers.get(r.id));
          this.#idleTimers.delete(r.id);
          this.#broadcast({ type: 'session', sessionId: r.id, state: 'idle', mode: r.mode, model: r.model });
          this.#broadcast({ type: 'sessions_changed' });
        },
      },
      start,
    );
    this.#runners.set(runner.id, runner);
    return runner;
  }

  #scheduleClose(runner: Runner): void {
    clearTimeout(this.#idleTimers.get(runner.id));
    this.#idleTimers.delete(runner.id);
    if (runner.state !== 'idle' || runner.closed) return;
    const timer = setTimeout(() => {
      if (runner.busy) this.#scheduleClose(runner);
      else runner.close();
    }, IDLE_CLOSE_MS);
    timer.unref();
    this.#idleTimers.set(runner.id, timer);
  }

  async #rememberSize(runner: Runner): Promise<void> {
    // Claude Code writes the title and a few bookkeeping lines just after a turn ends.
    await new Promise((r) => setTimeout(r, 1_500).unref());
    if (runner.state === 'idle') runner.settledSize = (await this.#backend.getSessionInfo(runner.id))?.fileSize ?? null;
  }

  async #attention(id: string, reason: 'needs_you' | 'finished' | 'failed', body: string): Promise<void> {
    const info = await this.#backend.getSessionInfo(id).catch(() => undefined);
    const title = info?.summary ?? this.#titles.get(id) ?? 'Session';
    this.#broadcast({ type: 'attention', sessionId: id, reason, title, body: body.slice(0, 400) });
  }

  async #refreshLive(maxAgeMs: number): Promise<void> {
    if (Date.now() - this.#liveAt < maxAgeMs) return;
    const rows = await this.#backend.listLive();
    const next = new Map(rows.filter((r) => !this.#ownPids.has(r.pid)).map((r) => [r.sessionId, r]));
    const before = this.#live;
    this.#live = next;
    const first = this.#liveAt === 0;
    this.#liveAt = Date.now();
    if (first) return;

    let changed = false;
    for (const id of new Set([...before.keys(), ...next.keys()])) {
      const was = before.get(id);
      const now = next.get(id);
      if (was?.status === now?.status && was?.kind === now?.kind) continue;
      changed = true;
      if (!this.#runners.has(id)) {
        this.#broadcast({ type: 'session', sessionId: id, state: liveState(now), mode: null, model: null });
      }
      if (was?.status === 'busy' && now?.status === 'idle') void this.#attention(id, 'finished', 'Finished on your computer.');
      if (was && was.status !== 'waiting' && now?.status === 'waiting') {
        void this.#attention(id, 'needs_you', 'Waiting for an answer on your computer.');
      }
    }
    if (changed) this.#broadcast({ type: 'sessions_changed' });
  }

  async #summary(info: SDKSessionInfo): Promise<SessionSummary> {
    const runner = this.#runners.get(info.sessionId);
    const live = this.#live.get(info.sessionId);
    const cwd = await this.#cwd(info);
    return {
      id: info.sessionId,
      title: info.summary,
      project: projectName(cwd),
      cwd,
      branch: info.gitBranch && info.gitBranch !== 'HEAD' ? info.gitBranch : null,
      updatedAt: info.lastModified,
      state: runner && runner.state !== 'idle' ? runner.state : liveState(live),
      openIn: live?.kind ?? null,
    };
  }

  #unsavedSummary(r: Runner): SessionSummary {
    return {
      id: r.id,
      title: this.#titles.get(r.id) ?? 'New session',
      project: projectName(r.cwd),
      cwd: r.cwd,
      branch: null,
      updatedAt: Date.now(),
      state: r.state,
      openIn: null,
    };
  }

  async #cwd(info: SDKSessionInfo): Promise<string | null> {
    if (info.cwd) return info.cwd;
    let cwd = this.#cwds.get(info.sessionId);
    if (cwd === undefined) {
      cwd = await cwdFromTranscript(info.sessionId);
      this.#cwds.set(info.sessionId, cwd);
    }
    return cwd;
  }

  async #readItems(id: string, cwd: string | null): Promise<Item[]> {
    const messages = await this.#backend.getSessionMessages(id, {
      ...(cwd ? { dir: cwd } : {}),
      includeSystemMessages: false,
    });
    const items = new Map<string, Item>();
    for (const m of messages) applyMessage(items, m);
    return [...items.values()];
  }

  #follow(id: string): { stop(): void } {
    let stopped = false;
    let timer: NodeJS.Timeout;
    let seen: Map<string, string> | null = null;
    let stamp = '';
    const tick = async () => {
      let delay = WATCH_POLL_MS;
      try {
        const info = await this.#backend.getSessionInfo(id);
        const now = `${info?.lastModified}:${info?.fileSize}`;
        // Our own process already streams its messages.
        if (info && !this.#runners.has(id) && now !== stamp) {
          const started = Date.now();
          const items = await this.#readItems(id, await this.#cwd(info));
          // Huge transcripts take a while to read; back off so they don't hog the computer.
          delay = Math.max(delay, (Date.now() - started) * 8);
          stamp = now;
          const next = new Map(items.map((i) => [i.id, i.kind === 'tool' ? i.status : '']));
          // The first pass repeats the newest items, in case some landed while the phone was loading.
          const fresh = seen
            ? items.filter((i) => seen!.get(i.id) !== next.get(i.id))
            : (this.#live.get(id)?.status ?? 'idle') === 'idle'
              ? settleTools(items.slice(-10))
              : items.slice(-10);
          seen = next;
          if (fresh.length > 0 && !stopped) this.#broadcast({ type: 'items', sessionId: id, items: fresh });
        }
      } catch (error) {
        console.error(`Could not follow session ${id}:`, error instanceof Error ? error.message : error);
      }
      if (!stopped) timer = setTimeout(tick, delay);
    };
    timer = setTimeout(tick, 0);
    return {
      stop() {
        stopped = true;
        clearTimeout(timer);
      },
    };
  }
}

function logLiveError(error: unknown): void {
  console.error('Could not list open sessions:', error instanceof Error ? error.message : error);
}

/** Lays a running process's items over the saved ones; whichever is only in memory goes in by time. */
export function mergeItems(saved: Item[], running: Map<string, Item>): Item[] {
  const merged = new Map(saved.map((i) => [i.id, i]));
  const savedNotices = new Set(saved.flatMap((i) => (i.kind === 'notice' ? [i.text] : [])));
  let added = false;
  for (const item of running.values()) {
    const known = merged.get(item.id);
    if (!known && item.kind === 'notice' && savedNotices.has(item.text)) continue;
    if (!known) added = true;
    merged.set(item.id, known ? { ...item, ts: known.ts } : item);
  }
  const items = [...merged.values()];
  return added ? items.sort((a, b) => a.ts - b.ts) : items;
}
