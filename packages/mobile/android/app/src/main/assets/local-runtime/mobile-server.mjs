// Single source of truth for the chroot Node entry point.
// Copied verbatim into the offline rootfs by build-offline-rootfs.sh and by
// UbuntuRootfsInstaller at install time; never maintain a second copy.
import { readFileSync, unlinkSync } from 'node:fs';

process.stdout.on('error', () => {});
process.stderr.on('error', () => {});

console.error('OPENCHAMBER_SERVER_STAGE:node_entry');
const port = Number(process.env.OPENCHAMBER_PORT || '43821');
const dataDir = process.env.OPENCHAMBER_DATA_DIR || '/home/openchamber/.openchamber';
const passwordPath = `${dataDir}/.ui-password`;
const password = readFileSync(passwordPath, 'utf8').trim();
try { unlinkSync(passwordPath); } catch {}
if (!Number.isInteger(port) || port < 1024 || port > 65535) throw new Error('Invalid local server port');
if (!password) throw new Error('Missing local UI password');
process.chdir('/workspace');
const { startWebUiServer } = await import('@openchamber/web/server/index.js');
console.error('OPENCHAMBER_SERVER_STAGE:module_loaded');
const handle = await startWebUiServer({
  port,
  host: '127.0.0.1',
  uiPassword: password,
  attachSignals: false,
  exitOnShutdown: false,
});
console.error('OPENCHAMBER_SERVER_STAGE:server_started');
let stopping = false;
const stop = async () => {
  if (stopping) return;
  stopping = true;
  try { await handle.stop({ exitProcess: false }); } finally { process.exit(0); }
};
process.once('SIGTERM', () => { void stop(); });
process.once('SIGINT', () => { void stop(); });
console.log('OPENCHAMBER_LOCAL_SERVER_READY');
