import type { Item } from './types.ts';

/** The parts of a message we read; both SDK stream messages and stored transcript messages fit. */
export interface RawMessage {
  type: string;
  uuid?: string;
  message?: unknown;
  parent_tool_use_id?: string | null;
  timestamp?: string;
  isCompactSummary?: boolean;
  is_meta?: boolean;
  isSynthetic?: boolean;
}

const MAX_OUTPUT = 6_000;
const MAX_INPUT = 6_000;

export function clip(text: string, max: number): string {
  return text.length <= max ? text : `${text.slice(0, max)}\n… ${text.length - max} more characters`;
}

/** Drops the context blocks that editors and hooks attach to a prompt, leaving what the person typed. */
export function cleanUserText(text: string): string {
  const command = /<command-name>([\s\S]*?)<\/command-name>/.exec(text);
  if (command) {
    const args = /<command-args>([\s\S]*?)<\/command-args>/.exec(text)?.[1] ?? '';
    return `${command[1].trim()} ${args.trim()}`.trim();
  }
  return text
    .replace(/<(system-reminder|ide_opened_file|ide_selection|ide_diagnostics|task-notification|local-command-caveat)\b[^>]*>[\s\S]*?<\/\1>/g, '')
    .replace(/<local-command-std(out|err)>[\s\S]*?<\/local-command-std\1>/g, '')
    .trim();
}

const str = (v: unknown): string => (typeof v === 'string' ? v : '');

const firstLine = (s: string): string => s.trim().split('\n', 1)[0] ?? '';

const fileName = (p: string): string => p.split(/[\\/]/).pop() || p;

/** One line saying what a tool call does, in words that read well on a phone. */
export function toolTitle(name: string, input: Record<string, unknown>): string {
  const file = fileName(str(input.file_path) || str(input.notebook_path));
  switch (name) {
    case 'Bash':
    case 'PowerShell':
      return str(input.description) || firstLine(str(input.command)) || name;
    case 'Read':
      return `Read ${file}`;
    case 'Write':
      return `Write ${file}`;
    case 'Edit':
    case 'NotebookEdit':
      return `Edit ${file}`;
    case 'Grep':
      return `Search for ${str(input.pattern)}`;
    case 'Glob':
      return `Find files ${str(input.pattern)}`;
    case 'WebFetch':
      return `Open ${str(input.url)}`;
    case 'WebSearch':
      return `Search the web for ${str(input.query)}`;
    case 'Agent':
    case 'Task':
      return `Subagent: ${str(input.description)}`;
    case 'Skill':
      return `Skill: ${str(input.skill)}`;
    case 'AskUserQuestion':
      return 'Asked a question';
    case 'ExitPlanMode':
      return 'Proposed a plan';
    default: {
      if (name.startsWith('mcp__')) {
        const [, server, ...tool] = name.split('__');
        return `${tool.join(' ').replaceAll('_', ' ')} (${server.replaceAll('_', ' ')})`;
      }
      return str(input.description) || name;
    }
  }
}

/** The full thing being run or changed, for the expanded view and for approval cards. */
export function toolDetail(name: string, input: Record<string, unknown>, max = MAX_INPUT): string {
  if ((name === 'Bash' || name === 'PowerShell') && typeof input.command === 'string') {
    return clip(input.command, max) + (input.dangerouslyDisableSandbox === true ? '\n\n(Runs outside the sandbox)' : '');
  }
  if (name === 'ExitPlanMode') return str(input.plan);
  if (name === 'Edit') {
    const prefix = (sign: string, s: string) => s.split('\n').map((l) => `${sign} ${l}`).join('\n');
    const every = input.replace_all === true ? ' (every occurrence)' : '';
    return clip(
      `${str(input.file_path)}${every}\n${prefix('-', str(input.old_string))}\n${prefix('+', str(input.new_string))}`,
      max,
    );
  }
  if (name === 'Write') return clip(`${str(input.file_path)}\n${str(input.content)}`, max);
  const keys = Object.keys(input);
  if (keys.length === 0) return '';
  if (keys.length === 1 && typeof input[keys[0]] === 'string') return clip(str(input[keys[0]]), max);
  return clip(JSON.stringify(input, null, 2), max);
}

function resultText(content: unknown): string {
  if (typeof content === 'string') return content;
  if (!Array.isArray(content)) return '';
  return content
    .map((b) => (b?.type === 'text' ? str(b.text) : b?.type === 'image' ? '[image]' : ''))
    .filter(Boolean)
    .join('\n');
}

/**
 * Turns raw messages into display items. Tool results are folded into the item of the call they
 * answer, so `items` must hold the calls seen so far. Returns the items that were added or changed.
 */
export function applyMessage(items: Map<string, Item>, msg: RawMessage): Item[] {
  // Subagent chatter belongs to its parent tool call, which already has an item.
  if (msg.parent_tool_use_id || !msg.uuid) return [];
  if (msg.type !== 'user' && msg.type !== 'assistant') return [];

  const ts = msg.timestamp ? Date.parse(msg.timestamp) : Date.now();
  const changed: Item[] = [];
  const put = (item: Item) => {
    items.set(item.id, item);
    changed.push(item);
  };

  if (msg.isCompactSummary) {
    put({ id: msg.uuid, kind: 'notice', tone: 'info', ts, text: 'Earlier messages were summarized to free up space.' });
    return changed;
  }

  const content = (msg.message as { content?: unknown } | undefined)?.content;
  const blocks: any[] = typeof content === 'string' ? [{ type: 'text', text: content }] : Array.isArray(content) ? content : [];

  blocks.forEach((block, i) => {
    const id = `${msg.uuid}:${i}`;
    switch (block?.type) {
      case 'text': {
        if (msg.type === 'assistant') {
          if (str(block.text).trim()) put({ id, kind: 'assistant', text: block.text, ts });
        } else if (!msg.is_meta && !msg.isSynthetic) {
          const text = cleanUserText(str(block.text));
          if (/^\[Request interrupted by user/.test(text)) {
            put({ id, kind: 'notice', tone: 'info', text: 'Stopped.', ts });
          } else if (text) {
            put({ id, kind: 'user', text, ts });
          }
        }
        break;
      }
      case 'image':
        if (msg.type === 'user' && !msg.is_meta) put({ id, kind: 'user', text: '[image]', ts });
        break;
      case 'thinking':
        if (str(block.thinking).trim()) put({ id, kind: 'thinking', text: block.thinking, ts });
        break;
      case 'tool_use': {
        const input = (block.input ?? {}) as Record<string, unknown>;
        put({
          id: block.id,
          kind: 'tool',
          ts,
          name: block.name,
          title: clip(toolTitle(block.name, input), 200),
          input: toolDetail(block.name, input),
          output: '',
          status: 'running',
        });
        break;
      }
      case 'tool_result': {
        const call = items.get(block.tool_use_id);
        if (call?.kind === 'tool') {
          put({
            ...call,
            output: clip(resultText(block.content), MAX_OUTPUT),
            status: block.is_error ? 'error' : 'ok',
          });
        }
        break;
      }
    }
  });
  return changed;
}

/** A call with no recorded result can only still be running while its session is. */
export function settleTools(items: Iterable<Item>): Item[] {
  return [...items].map((it) =>
    it.kind === 'tool' && it.status === 'running' ? { ...it, status: 'error' as const, output: it.output || 'Did not finish.' } : it,
  );
}
