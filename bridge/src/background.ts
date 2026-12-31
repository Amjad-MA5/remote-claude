import { appendFileSync, mkdirSync, renameSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { format } from 'node:util';
import { dataDir } from './config.ts';

const MAX_LOG = 512 * 1024;

/** Without a window there is nobody to read the console, so its messages go to ~/.tether/bridge.log. */
export function logToFile(file = join(dataDir, 'bridge.log')): void {
  mkdirSync(dataDir, { recursive: true, mode: 0o700 });
  if ((statSync(file, { throwIfNoEntry: false })?.size ?? 0) > MAX_LOG) renameSync(file, `${file}.old`);
  const write = (...parts: unknown[]) =>
    appendFileSync(file, `${new Date().toLocaleString('sv')} ${format(...parts)}\n`, { mode: 0o600 });
  console.log = write;
  console.error = write;
  process.on('uncaughtException', (error) => {
    write('The bridge stopped unexpectedly:', error);
    process.exit(1);
  });
}
