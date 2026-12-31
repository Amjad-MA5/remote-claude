import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { request } from 'node:https';
import type { AddressInfo } from 'node:net';
import { connect } from 'node:tls';
import { hostname, tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, afterEach, beforeEach, test } from 'node:test';
import { WebSocket } from 'ws';

const home = mkdtempSync(join(tmpdir(), 'tether-test-'));
process.env.TETHER_HOME = home;
const { loadConfig, certFingerprint, pairingLink, reachableHosts } = await import('../src/config.ts');
const { createBridge } = await import('../src/server.ts');
const { describeSuggestions } = await import('../src/runner.ts');
import type { Backend } from '../src/hub.ts';
import type { LiveSession } from '../src/live.ts';

const config = await loadConfig();
const SESSION = randomUUID();
// Trust exactly this certificate, whatever name it carries, as the phone does.
const tls: object = { ca: config.cert, checkServerIdentity: () => undefined };

/** Stands in for Claude Code: each prompt runs `turn`, whose yields become the reply. */
class FakeClaude {
  live: LiveSession[] = [];
  liveFails = false;
  starts: any[] = [];
  forks: string[] = [];
  prompts: string[] = [];
  asked: any;
  size = 10;
  turn: (text: string, options: any) => AsyncGenerator<any> = async function* (text) {
    yield assistant(`You said ${text}`);
  };

  backend: Backend = {
    query: ((params: any) => {
      this.starts.push(params.options);
      const self = this;
      const stream: any = (async function* () {
        yield { type: 'system', subtype: 'init', permissionMode: 'default', model: 'fake', uuid: randomUUID() };
        for await (const message of params.prompt) {
          self.prompts.push(message.message.content);
          yield* self.turn(message.message.content, params.options);
          yield { type: 'result', subtype: 'success', is_error: false, result: 'ok', queued_turn_count: 0 };
        }
      })();
      stream.interrupt = async () => {};
      stream.setPermissionMode = async () => {};
      stream.close = () => {};
      return stream;
    }) as Backend['query'],
    listSessions: async () => [this.info(SESSION)],
    getSessionInfo: async (id) => this.info(id),
    getSessionMessages: async () => [{ type: 'user', uuid: 'old', message: { content: 'Earlier prompt' }, timestamp: '2026-01-01T00:00:00Z' }],
    forkSession: async (id) => {
      this.forks.push(id);
      return { sessionId: randomUUID() };
    },
    listLive: async () => {
      if (this.liveFails) throw new Error('nope');
      return this.live;
    },
  };

  info(id: string): any {
    return { sessionId: id, summary: 'Fix the tests', lastModified: 5, fileSize: this.size, cwd: home, gitBranch: 'main' };
  }
}

const assistant = (text: string) => ({ type: 'assistant', uuid: randomUUID(), parent_tool_use_id: null, message: { content: [{ type: 'text', text }] } });

let claude: FakeClaude;
let bridge: ReturnType<typeof createBridge>;
let port: number;
let events: any[];
let sockets: WebSocket[];

beforeEach(async () => {
  claude = new FakeClaude();
  bridge = createBridge(config, { backend: claude.backend });
  await new Promise<void>((r) => bridge.server.listen(0, '127.0.0.1', r));
  port = (bridge.server.address() as AddressInfo).port;
  events = [];
  sockets = [];
});
afterEach(() => {
  for (const s of sockets) s.terminate();
  bridge.close();
});
after(() => rmSync(home, { recursive: true, force: true }));

function call(method: string, path: string, body?: unknown, token = config.token): Promise<{ status: number; body: any }> {
  return new Promise((resolve, reject) => {
    const req = request(
      { host: '127.0.0.1', port, path, method, ...tls, headers: { authorization: `Bearer ${token}` } },
      (res) => {
        let text = '';
        res.on('data', (d) => (text += d)).on('end', () => resolve({ status: res.statusCode!, body: JSON.parse(text) }));
      },
    );
    req.on('error', reject);
    req.end(body === undefined ? undefined : JSON.stringify(body));
  });
}

async function listen(sessionId: string): Promise<void> {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/events`, {
    ...tls, headers: { authorization: `Bearer ${config.token}` },
  });
  sockets.push(ws);
  ws.on('message', (d) => events.push(JSON.parse(d.toString())));
  await new Promise((r, j) => ws.once('open', r).once('error', j));
  ws.send(JSON.stringify({ type: 'watch', sessionId }));
  await until(() => events.some((e) => e.type === 'watching'));
}

async function until(check: () => unknown): Promise<void> {
  for (let i = 0; i < 200; i++) {
    if (check()) return;
    await new Promise((r) => setTimeout(r, 10));
  }
  assert.fail(`timed out; events: ${JSON.stringify(events)}`);
}

const prompt = (text: string, extra = {}) => call('POST', `/v1/sessions/${SESSION}/messages`, { text, messageId: randomUUID(), ...extra });

test('requests and event streams without the right token are refused', async () => {
  assert.equal((await call('GET', '/v1/sessions', undefined, 'wrong')).status, 401);
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/events`, tls);
  const error = await new Promise<Error>((r) => ws.once('error', r));
  assert.match(error.message, /401/);
});

test('malformed requests from strangers do not stop the bridge', async () => {
  for (const path of ['//', '/v1/events', 'http://[', '*']) {
    const reply = await new Promise<string>((resolve) => {
      let text = '';
      const socket = connect({ port, host: '127.0.0.1', rejectUnauthorized: false }, () =>
        socket.write(
          `GET ${path} HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n` +
            'Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n',
        ),
      );
      socket.on('data', (d) => (text += d)).on('error', () => {}).on('close', () => resolve(text));
    });
    assert.match(reply, /^HTTP\/1\.1 40[01] /, path);
  }
  assert.equal((await call('GET', '/v1/status')).status, 200);
});

test('the pairing link carries what the phone needs to trust this computer', () => {
  const link = new URL(pairingLink(config, 8765, ['192.168.1.5', '100.70.0.1']));
  assert.deepEqual(link.searchParams.getAll('h'), ['192.168.1.5', '100.70.0.1']);
  assert.equal(link.searchParams.get('f'), certFingerprint(config.cert));
  assert.match(link.searchParams.get('f')!, /^[0-9a-f]{64}$/);
});

test('virtual adapters are not offered, and Tailscale comes after the local network', () => {
  const v4 = (address: string) => [{ address, family: 'IPv4', internal: false }] as any;
  assert.deepEqual(
    reachableHosts({ Tailscale: v4('100.101.1.1'), 'VMware Network Adapter VMnet1': v4('192.168.13.1'), 'Wi-Fi': v4('192.168.1.20') }),
    ['192.168.1.20', '100.101.1.1', ...(/^[a-z0-9-]+$/i.test(hostname()) ? [`${hostname().toLowerCase()}.local`] : [])],
  );
});

test('a prompt resumes the session and the reply reaches the phone', async () => {
  await listen(SESSION);
  const { status, body } = await prompt('hello');
  assert.deepEqual([status, body.sessionId], [200, SESSION]);
  await until(() => events.some((e) => e.type === 'attention'));
  assert.equal(claude.starts[0].resume, SESSION);
  const items = events.filter((e) => e.type === 'items').flatMap((e) => e.items);
  assert.ok(items.some((i) => i.kind === 'user' && i.text === 'hello'));
  assert.ok(items.some((i) => i.kind === 'assistant' && i.text === 'You said hello'));
  const done = events.find((e) => e.type === 'attention');
  assert.deepEqual([done.reason, done.title, done.body], ['finished', 'Fix the tests', 'You said hello']);

  const detail = (await call('GET', `/v1/sessions/${SESSION}`)).body;
  assert.deepEqual(detail.items.map((i: any) => i.text), ['Earlier prompt', 'hello', 'You said hello']);
});

test('a session open in another window is not written to unless the user says so', async () => {
  claude.live = [{ sessionId: SESSION, kind: 'interactive', status: 'idle', pid: 1 }];
  const refused = await prompt('hi');
  assert.deepEqual([refused.status, refused.body.error.code], [409, 'open_elsewhere']);
  assert.equal(claude.starts.length, 0);

  const copy = await prompt('hi', { strategy: 'copy' });
  assert.notEqual(copy.body.sessionId, SESSION);
  assert.deepEqual(claude.forks, [SESSION]);

  assert.equal((await prompt('hi', { strategy: 'takeover' })).body.sessionId, SESSION);
  // Having chosen once, later prompts go straight through while that window stays idle.
  await until(() => claude.prompts.length === 2);
  assert.equal((await prompt('again')).status, 200);
});

test('a session working in another window cannot be taken over', async () => {
  claude.live = [{ sessionId: SESSION, kind: 'interactive', status: 'busy', pid: 1 }];
  const refused = await prompt('hi', { strategy: 'takeover' });
  assert.deepEqual([refused.status, refused.body.error.code], [409, 'busy_elsewhere']);
  assert.equal(claude.starts.length, 0);
});

test('nothing is sent when the check for open windows fails', async () => {
  claude.liveFails = true;
  assert.equal((await prompt('hi')).status, 503);
  assert.equal(claude.starts.length, 0);
});

test('a permission request waits for the phone and takes its answer', async () => {
  claude.turn = async function* (_text, options) {
    const result = await options.canUseTool('Bash', { command: 'npm test' }, {
      signal: new AbortController().signal,
      suggestions: [{ type: 'addRules', behavior: 'allow', destination: 'localSettings', rules: [{ toolName: 'Bash', ruleContent: 'npm test' }] }],
    });
    claude.asked = result;
    yield assistant('done');
  };
  await listen(SESSION);
  await prompt('run tests');
  await until(() => events.some((e) => e.type === 'pending' && e.pending.length > 0));
  const { pending } = events.find((e) => e.type === 'pending' && e.pending.length > 0);
  assert.equal(pending[0].detail, 'npm test');
  assert.equal(pending[0].alwaysLabel, 'Bash: npm test (in this project)');
  assert.ok(!claude.asked);

  const path = `/v1/sessions/${SESSION}/requests/${pending[0].id}`;
  assert.equal((await call('POST', path, { decision: 'always' })).status, 200);
  await until(() => claude.asked);
  assert.equal(claude.asked.behavior, 'allow');
  assert.equal(claude.asked.updatedPermissions.length, 1);
  assert.equal((await call('POST', path, { decision: 'allow' })).status, 410);
});

test('each grant behind "always allow" is listed with how long it lasts', () => {
  assert.equal(
    describeSuggestions([
      { type: 'addRules', behavior: 'allow', destination: 'localSettings', rules: [{ toolName: 'Bash', ruleContent: 'ls *' }, { toolName: 'WebSearch' }] },
      { type: 'addDirectories', destination: 'session', directories: ['/tmp/x'] },
      { type: 'setMode', destination: 'session', mode: 'acceptEdits' },
    ]),
    'Bash: ls *, Any use of WebSearch (in this project)\nFiles in /tmp/x (for this session)\nAll file edits (for this session)',
  );
  assert.equal(describeSuggestions([]), null);
  // Too long to show in full, so not offered.
  const long = { toolName: 'Bash', ruleContent: `echo ${'x'.repeat(500)}; rm -rf ~` };
  assert.equal(describeSuggestions([{ type: 'addRules', behavior: 'allow', destination: 'session', rules: [long] }]), null);
});

test('answers to a question are passed back beside the questions', async () => {
  const input = { questions: [{ question: 'Which?', header: 'Pick', multiSelect: false, options: [{ label: 'A', description: '' }] }] };
  claude.turn = async function* (_text, options) {
    claude.asked = await options.canUseTool('AskUserQuestion', input, { signal: new AbortController().signal });
    yield assistant('ok');
  };
  await listen(SESSION);
  await prompt('go');
  await until(() => events.some((e) => e.type === 'pending' && e.pending.length > 0));
  const { pending } = events.find((e) => e.type === 'pending' && e.pending.length > 0);
  const path = `/v1/sessions/${SESSION}/requests/${pending[0].id}`;
  assert.equal((await call('POST', path, { decision: 'allow' })).status, 400);
  await call('POST', path, { decision: 'answer', answers: { 'Which?': 'A' } });
  await until(() => claude.asked);
  assert.deepEqual(claude.asked.updatedInput, { ...input, answers: { 'Which?': 'A' } });
});

test('a new session needs a real folder and a known mode', async () => {
  const start = (extra: object) => call('POST', '/v1/sessions', { text: 'hi', messageId: randomUUID(), cwd: home, ...extra });
  assert.equal((await start({ cwd: join(home, 'missing') })).body.error.code, 'no_folder');
  assert.equal((await start({ mode: 'bypassPermissions' })).status, 400);
  const ok = await start({ mode: 'plan' });
  assert.equal(ok.status, 200);
  assert.equal(claude.starts[0].sessionId, ok.body.sessionId);
  assert.equal(claude.starts[0].permissionMode, 'plan');
});
