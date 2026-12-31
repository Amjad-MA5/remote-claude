import { hostname } from 'node:os';
import { parseArgs } from 'node:util';
import qrcode from 'qrcode-terminal';
import { logToFile } from './background.ts';
import { loadConfig, pairingLink, reachableHosts, resetConfig, saveConfig } from './config.ts';
import { createBridge } from './server.ts';

const { values } = parseArgs({
  options: {
    port: { type: 'string', default: process.env.TETHER_PORT ?? '8765' },
    host: { type: 'string', multiple: true },
    pair: { type: 'boolean', default: false },
    reset: { type: 'boolean', default: false },
    background: { type: 'boolean', default: false },
    help: { type: 'boolean', short: 'h', default: false },
  },
});

if (values.help) {
  console.log(`Tether bridge

  npm start                 Run the bridge. Shows the pairing code until a phone has paired.
  npm run pair              Run it and show the pairing code again.
  npm run reset             Make a new code. Phones that were paired stop working.

  -- --port 8765            Listen on another port.
  -- --host my-pc.example   Add an address to the pairing code. Repeat for more.
  -- --background           Write messages to ~/.tether/bridge.log instead of the screen.`);
  process.exit(0);
}

if (values.background) logToFile();

const port = Number(values.port);
if (!Number.isInteger(port) || port < 1 || port > 65535) {
  console.error(`${values.port} is not a valid port.`);
  process.exit(1);
}

if (values.reset) resetConfig();
const config = await loadConfig();

const currentHosts = () => [...(values.host ?? []), ...reachableHosts()];

const bridge = createBridge(config, {
  hosts: currentHosts,
  onPaired() {
    config.paired = true;
    saveConfig(config);
    console.log('Phone paired.');
  },
});

function showCode(hosts: string[]): void {
  const link = pairingLink(config, port, hosts);
  console.log('\nScan this in the Tether app. Anyone who has it can run commands on this computer.\n');
  qrcode.generate(link, { small: true });
  console.log(`\nOr paste this:\n${link}\n`);
}

bridge.server.on('error', (error: NodeJS.ErrnoException) => {
  if (error.code === 'EADDRINUSE' && values.pair) {
    showCode(currentHosts());
    console.log(`Something already runs on port ${port}. If that is the bridge, this code works with it.`);
    process.exit(0);
  }
  console.error(
    error.code === 'EADDRINUSE'
      ? `Port ${port} is taken. Is the bridge already running? Otherwise pick another with: npm start -- --port 8766`
      : `The bridge could not start: ${error.message}`,
  );
  process.exit(1);
});

bridge.server.listen(port, () => {
  const hosts = currentHosts();
  console.log(`Tether bridge is running on ${hostname()}, port ${port}.`);
  console.log(hosts.length > 0 ? `Reachable at: ${hosts.join(', ')}` : 'No network connection found.');
  if (values.background) {
    // The code is as good as a password, so it stays out of the log.
    if (!config.paired) console.log('No phone has paired yet. To show the code: npm run pair');
  } else if (values.pair || values.reset || !config.paired) {
    showCode(hosts);
  } else {
    console.log('Already paired. To add a phone: npm run pair');
  }
  if (!values.background) console.log('Press Ctrl+C to stop.');
});

// SIGHUP is what closing the window sends.
for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP'] as const) {
  process.on(signal, () => {
    bridge.close();
    // Give Claude Code a moment to save before leaving.
    setTimeout(() => process.exit(0), 2_500);
  });
}
