import { createHash, randomBytes, timingSafeEqual, X509Certificate } from 'node:crypto';
import { mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { homedir, hostname, networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { generate } from 'selfsigned';

export interface Config {
  token: string;
  cert: string;
  key: string;
  /** Set the first time a phone signs in, so later starts don't print the code again. */
  paired: boolean;
}

export const dataDir = process.env.TETHER_HOME ?? join(homedir(), '.tether');
const file = join(dataDir, 'config.json');

export function saveConfig(config: Config): void {
  mkdirSync(dataDir, { recursive: true, mode: 0o700 });
  writeFileSync(file, JSON.stringify(config, null, 2), { mode: 0o600 });
}

export function resetConfig(): void {
  rmSync(file, { force: true });
}

export async function loadConfig(): Promise<Config> {
  let raw: string | null = null;
  try {
    raw = readFileSync(file, 'utf8');
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== 'ENOENT') throw error;
  }
  if (raw !== null) return JSON.parse(raw) as Config;

  const notAfterDate = new Date();
  notAfterDate.setFullYear(notAfterDate.getFullYear() + 20);
  // The phone trusts this exact certificate by fingerprint, so its names and issuer don't matter.
  const pems = await generate([{ name: 'commonName', value: 'tether-bridge' }], {
    keyType: 'ec',
    curve: 'P-256',
    algorithm: 'sha256',
    notAfterDate,
  });
  const config: Config = {
    token: randomBytes(32).toString('base64url'),
    cert: pems.cert,
    key: pems.private,
    paired: false,
  };
  saveConfig(config);
  return config;
}

export function certFingerprint(cert: string): string {
  return new X509Certificate(cert).fingerprint256.replaceAll(':', '').toLowerCase();
}

export function tokenMatches(expected: string, header: string | undefined): boolean {
  if (!header?.startsWith('Bearer ')) return false;
  const digest = (s: string) => createHash('sha256').update(s).digest();
  return timingSafeEqual(digest(header.slice(7)), digest(expected));
}

const VIRTUAL = /vmware|virtualbox|vethernet|hyper-v|docker|wsl|vbox|br-|veth/i;

/** Addresses a phone could reach, most likely first. Tailscale's 100.64/10 range goes last: it works from anywhere, but slower. */
export function reachableHosts(interfaces = networkInterfaces()): string[] {
  const lan: string[] = [];
  const tailnet: string[] = [];
  for (const [name, addresses] of Object.entries(interfaces)) {
    if (VIRTUAL.test(name)) continue;
    for (const a of addresses ?? []) {
      if (a.family !== 'IPv4' || a.internal || a.address.startsWith('169.254.')) continue;
      const [first, second] = a.address.split('.').map(Number);
      (first === 100 && second >= 64 && second < 128 ? tailnet : lan).push(a.address);
    }
  }
  // The .local name survives the router handing out a new address, on phones that can look it up.
  const name = /^[a-z0-9-]+$/i.test(hostname()) ? [`${hostname().toLowerCase()}.local`] : [];
  return lan.length + tailnet.length > 0 ? [...lan, ...tailnet, ...name] : [];
}

export function pairingLink(config: Config, port: number, hosts: string[]): string {
  const params = new URLSearchParams();
  for (const h of hosts) params.append('h', h);
  params.set('p', String(port));
  params.set('t', config.token);
  params.set('f', certFingerprint(config.cert));
  params.set('n', hostname());
  return `tether://pair?${params}`;
}
