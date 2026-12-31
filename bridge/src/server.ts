import type { IncomingMessage, ServerResponse } from 'node:http';
import { createServer, type Server } from 'node:https';
import { hostname } from 'node:os';
import { WebSocket, WebSocketServer } from 'ws';
import { type Config, tokenMatches } from './config.ts';
import { type Backend, Hub, requireMode, requireUuid, type SendStrategy } from './hub.ts';
import type { RequestDecision, ServerEvent } from './types.ts';
import { HttpError } from './types.ts';

const MAX_BODY = 1024 * 1024;
const PING_MS = 25_000;

interface Client {
  socket: WebSocket;
  watching: string | null;
  alive: boolean;
}

async function readJson(req: IncomingMessage): Promise<Record<string, unknown>> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req as AsyncIterable<Buffer>) {
    size += chunk.length;
    if (size > MAX_BODY) throw new HttpError(413, 'too_large', 'That message is too long.');
    chunks.push(chunk);
  }
  if (size === 0) return {};
  try {
    const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if (body && typeof body === 'object' && !Array.isArray(body)) return body;
  } catch {
    // Reported below.
  }
  throw new HttpError(400, 'bad_request', 'Expected a JSON object.');
}

function requireText(value: unknown): string {
  if (typeof value !== 'string' || !value.trim()) throw new HttpError(400, 'bad_request', 'The message is empty.');
  return value;
}

function readStrategy(value: unknown): SendStrategy | undefined {
  if (value === undefined || value === null) return undefined;
  if (value === 'copy' || value === 'takeover') return value;
  throw new HttpError(400, 'bad_request', 'Unknown strategy.');
}

function readDecision(body: Record<string, unknown>): RequestDecision {
  switch (body.decision) {
    case 'allow':
    case 'always':
      return { decision: body.decision };
    case 'deny':
      return { decision: 'deny', message: typeof body.message === 'string' ? body.message : undefined };
    case 'answer': {
      const answers = body.answers;
      if (!answers || typeof answers !== 'object' || Object.values(answers).some((v) => typeof v !== 'string')) break;
      return { decision: 'answer', answers: answers as Record<string, string> };
    }
  }
  throw new HttpError(400, 'bad_request', 'Unknown decision.');
}

export interface Bridge {
  server: Server;
  close(): void;
}

export function createBridge(config: Config, options: { onPaired?: () => void; hosts?: () => string[]; backend?: Backend } = {}): Bridge {
  const clients = new Set<Client>();

  const broadcast = (event: ServerEvent) => {
    const text = JSON.stringify(event);
    for (const client of clients) {
      // Transcript traffic goes only to phones that have that session on screen.
      const detail = event.type === 'items' || event.type === 'partial' || event.type === 'pending';
      if (detail && client.watching !== event.sessionId) continue;
      if (client.socket.readyState === WebSocket.OPEN) client.socket.send(text);
    }
  };
  const hub = new Hub(broadcast, options.backend);

  async function route(req: IncomingMessage): Promise<unknown> {
    const url = new URL(req.url ?? '/', 'https://bridge');
    const [version, area, id, action, sub] = url.pathname.split('/').filter(Boolean);
    const at = `${req.method} ${[version, area, id && ':id', action, sub && ':sub'].filter(Boolean).join('/')}`;
    switch (at) {
      case 'GET v1/status':
        return { name: hostname(), hosts: options.hosts?.() ?? [] };
      case 'GET v1/sessions':
        return { sessions: await hub.list() };
      case 'GET v1/projects':
        return { projects: await hub.projects() };
      case 'POST v1/sessions': {
        const body = await readJson(req);
        const mode = body.mode === undefined || body.mode === null ? undefined : requireMode(body.mode);
        const cwd = typeof body.cwd === 'string' ? body.cwd : '';
        return { sessionId: hub.create(cwd, requireText(body.text), requireUuid(body.messageId), mode) };
      }
      case 'GET v1/sessions/:id': {
        const limit = Math.min(Math.max(Number(url.searchParams.get('limit')) || 100, 1), 5_000);
        return hub.detail(requireUuid(id), limit);
      }
      case 'POST v1/sessions/:id/messages': {
        const body = await readJson(req);
        const sessionId = await hub.send(
          requireUuid(id),
          requireText(body.text),
          requireUuid(body.messageId),
          readStrategy(body.strategy),
        );
        return { sessionId };
      }
      case 'POST v1/sessions/:id/interrupt':
        await hub.interrupt(requireUuid(id));
        return {};
      case 'POST v1/sessions/:id/mode':
        await hub.setMode(requireUuid(id), requireMode((await readJson(req)).mode));
        return {};
      case 'POST v1/sessions/:id/requests/:sub':
        hub.answer(requireUuid(id), requireUuid(sub), readDecision(await readJson(req)));
        return {};
      default:
        throw new HttpError(404, 'not_found', 'Unknown address.');
    }
  }

  let announced = config.paired;
  const authorized = (req: IncomingMessage): boolean => {
    if (!tokenMatches(config.token, req.headers.authorization)) return false;
    if (!announced) {
      announced = true;
      options.onPaired?.();
    }
    return true;
  };

  async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const reply = (status: number, body: unknown) => {
      res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
      res.end(JSON.stringify(body));
    };
    if (!authorized(req)) {
      reply(401, { error: { code: 'unauthorized', message: 'This phone is not paired with this computer.' } });
      return;
    }
    try {
      reply(200, await route(req));
    } catch (error) {
      if (error instanceof HttpError) {
        reply(error.status, { error: { code: error.code, message: error.message } });
      } else {
        console.error(`${req.method} ${req.url} failed:`, error);
        const message = error instanceof Error ? error.message : 'Something went wrong on the computer.';
        reply(500, { error: { code: 'internal', message } });
      }
    }
  }

  const server = createServer({ cert: config.cert, key: config.key, minVersion: 'TLSv1.2' }, (req, res) => {
    void handle(req, res);
  });

  const sockets = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 });
  server.on('upgrade', (req, socket, head) => {
    // Anyone on the network can get this far, so nothing here may throw: that would stop the bridge.
    socket.on('error', () => socket.destroy());
    if (req.url !== '/v1/events' || !authorized(req)) {
      socket.once('finish', () => socket.destroy());
      socket.end('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
      return;
    }
    sockets.handleUpgrade(req, socket, head, (ws) => {
      const client: Client = { socket: ws, watching: null, alive: true };
      clients.add(client);
      hub.setAudience(true);
      const syncWatched = () => hub.setWatched(new Set([...clients].flatMap((c) => (c.watching ? [c.watching] : []))));
      ws.on('pong', () => (client.alive = true));
      ws.on('message', (data) => {
        try {
          const message = JSON.parse(data.toString());
          if (message?.type !== 'watch') return;
          client.watching = message.sessionId === null ? null : requireUuid(message.sessionId);
          syncWatched();
          // Confirms the switch: everything after this point will reach the phone.
          ws.send(JSON.stringify({ type: 'watching', sessionId: client.watching }));
        } catch {
          ws.close(1008, 'Bad message');
        }
      });
      ws.on('error', () => ws.terminate());
      ws.on('close', () => {
        clients.delete(client);
        syncWatched();
        hub.setAudience(clients.size > 0);
      });
    });
  });

  const pinger = setInterval(() => {
    for (const client of clients) {
      if (!client.alive) {
        client.socket.terminate();
        continue;
      }
      client.alive = false;
      client.socket.ping();
    }
  }, PING_MS);

  return {
    server,
    close() {
      clearInterval(pinger);
      hub.close();
      for (const c of clients) c.socket.terminate();
      server.close();
      server.closeAllConnections();
    },
  };
}
