import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { promisify } from 'node:util';

export interface LiveSession {
  sessionId: string;
  kind: 'interactive' | 'background';
  status: 'busy' | 'waiting' | 'idle';
  pid: number;
}

const run = promisify(execFile);

/** Prefers the Claude Code binary that ships with the SDK, so both speak the same version. */
export function claudeBinary(): string {
  if (process.env.CLAUDE_PATH) return process.env.CLAUDE_PATH;
  try {
    const sdk = createRequire(import.meta.url).resolve('@anthropic-ai/claude-agent-sdk');
    const exe = process.platform === 'win32' ? 'claude.exe' : 'claude';
    const bundled = join(dirname(dirname(sdk)), `claude-agent-sdk-${process.platform}-${process.arch}`, exe);
    if (existsSync(bundled)) return bundled;
  } catch {
    // Fall through to whatever is on PATH.
  }
  return 'claude';
}

/** Environment for child processes, minus the markers of a Claude session the bridge was started from. */
export function childEnv(): Record<string, string | undefined> {
  const env = { ...process.env };
  for (const key of Object.keys(env)) {
    if (
      key === 'CLAUDECODE' ||
      key === 'CLAUDE_PID' ||
      /^CLAUDE_CODE_(ENTRYPOINT|SESSION_|CHILD_|MESSAGING_|SSE_PORT|HOST_|EXECPATH)/.test(key)
    ) {
      delete env[key];
    }
  }
  return env;
}

export function parseLive(json: string): LiveSession[] {
  const rows = JSON.parse(json) as Record<string, any>[];
  return rows
    .filter((r) => typeof r.sessionId === 'string' && typeof r.pid === 'number')
    .map((r) => ({
      sessionId: r.sessionId,
      pid: r.pid,
      kind: r.kind === 'background' ? 'background' : 'interactive',
      status:
        r.status === 'waiting' || r.state === 'blocked' || r.waitingFor
          ? 'waiting'
          : r.status === 'busy' || r.state === 'working'
            ? 'busy'
            : 'idle',
    }));
}

/** Sessions that other programs on this computer have open right now. */
export async function listLive(): Promise<LiveSession[]> {
  const { stdout } = await run(claudeBinary(), ['agents', '--json'], {
    env: childEnv() as NodeJS.ProcessEnv,
    timeout: 15_000,
    windowsHide: true,
    maxBuffer: 8 * 1024 * 1024,
  });
  return parseLive(stdout);
}
