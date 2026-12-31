import assert from 'node:assert/strict';
import { test } from 'node:test';
import { applyMessage, cleanUserText, settleTools, toolDetail } from '../src/transcript.ts';
import { mergeItems } from '../src/hub.ts';
import type { Item } from '../src/types.ts';

const at = '2026-01-01T00:00:00.000Z';

test('a tool result is folded into the call it answers', () => {
  const items = new Map<string, Item>();
  applyMessage(items, {
    type: 'assistant', uuid: 'a', timestamp: at,
    message: { content: [{ type: 'tool_use', id: 't1', name: 'Bash', input: { command: 'ls', description: 'List files' } }] },
  });
  const changed = applyMessage(items, {
    type: 'user', uuid: 'b', timestamp: at,
    message: { content: [{ type: 'tool_result', tool_use_id: 't1', content: [{ type: 'text', text: 'a.txt' }] }] },
  });
  assert.equal(items.size, 1);
  assert.deepEqual(changed, [
    { id: 't1', kind: 'tool', ts: Date.parse(at), name: 'Bash', title: 'List files', input: 'ls', output: 'a.txt', status: 'ok' },
  ]);
});

test('context added by editors and hooks is hidden from prompts', () => {
  assert.equal(cleanUserText('<ide_opened_file>x.ts</ide_opened_file>\nFix it<system-reminder>\nsecret\n</system-reminder>'), 'Fix it');
  assert.equal(cleanUserText('<command-name>/compact</command-name><command-args>keep tests</command-args>'), '/compact keep tests');
  assert.equal(cleanUserText('Use <div> and <b>bold</b>'), 'Use <div> and <b>bold</b>');
});

test('subagent, meta and empty messages are left out', () => {
  const items = new Map<string, Item>();
  applyMessage(items, { type: 'assistant', uuid: 'a', parent_tool_use_id: 't', message: { content: [{ type: 'text', text: 'inner' }] } });
  applyMessage(items, { type: 'user', uuid: 'b', is_meta: true, message: { content: 'meta' } });
  applyMessage(items, { type: 'assistant', uuid: 'c', message: { content: [{ type: 'thinking', thinking: '' }] } });
  assert.equal(items.size, 0);
});

test('unfinished calls in a resting session are shown as not finished', () => {
  const tool: Item = { id: 't', kind: 'tool', ts: 1, name: 'Bash', title: '', input: '', output: '', status: 'running' };
  assert.equal((settleTools([tool])[0] as { status: string }).status, 'error');
});

test('items only in memory are placed by time, and shared ones are not repeated', () => {
  const user = (id: string, ts: number): Item => ({ id, kind: 'user', text: id, ts });
  const merged = mergeItems([user('a', 1), user('c', 3)], new Map([['b', user('b', 2)], ['c', user('c', 99)]]));
  assert.deepEqual(merged.map((i) => [i.id, i.ts]), [['a', 1], ['b', 2], ['c', 3]]);
});

test('an edit is shown as removed and added lines', () => {
  assert.equal(toolDetail('Edit', { file_path: '/x', old_string: 'a\nb', new_string: 'c' }), '/x\n- a\n- b\n+ c');
});

test('an approval shows everything a tool was given, not just its command', () => {
  assert.equal(toolDetail('Bash', { command: 'ls', description: 'List' }), 'ls');
  assert.equal(toolDetail('Bash', { command: 'ls', dangerouslyDisableSandbox: true }), 'ls\n\n(Runs outside the sandbox)');
  assert.match(toolDetail('mcp__ssh__run', { command: 'ls', host: 'production' }), /production/);
  assert.match(toolDetail('Edit', { file_path: '/x', old_string: 'a', new_string: 'b', replace_all: true }), /every occurrence/);
});
