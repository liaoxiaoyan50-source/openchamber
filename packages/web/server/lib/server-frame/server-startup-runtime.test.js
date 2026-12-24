import { describe, expect, test, vi } from 'vitest';
import { EventEmitter } from 'node:events';
import { createServer } from 'node:http';
import { spawn } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createServerStartupRuntime } from './server-startup-runtime.js';

describe('passwordless LAN startup warning', () => {
  const listen = (server, bindHost, unauthenticatedLan, { port = 0, process = {} } = {}) =>
    createServerStartupRuntime({ process, server }).startListeningAndMaybeTunnel({
      port,
      bindHost,
      unauthenticatedLan,
      startupTunnelRequest: null,
      onTunnelReady: null,
    });

  test.each([
    { bindHost: '0.0.0.0', unauthenticatedLan: true, warnings: 1 },
    { bindHost: '0.0.0.0', unauthenticatedLan: false, warnings: 0 },
    { bindHost: '127.0.0.1', unauthenticatedLan: false, warnings: 0 },
  ])('logs $warnings warning(s) on $bindHost with unauthenticatedLan=$unauthenticatedLan', async ({
    bindHost, unauthenticatedLan, warnings,
  }) => {
    const server = createServer();
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const send = vi.fn((_message, acknowledge) => acknowledge(null));
    try {
      const { activePort } = await listen(server, bindHost, unauthenticatedLan, {
        process: { connected: true, send },
      });
      expect(send).toHaveBeenCalledExactlyOnceWith(
        { type: 'openchamber:ready', port: activePort, unauthenticatedLan },
        expect.any(Function),
      );
      expect(warn).toHaveBeenCalledTimes(warnings);
      if (warnings) {
        expect(warn).toHaveBeenCalledWith(expect.stringContaining('without UI authentication'));
      }
    } finally {
      warn.mockRestore();
      await new Promise((resolve) => server.close(resolve));
    }
  });

  test('does not warn if the opted-in LAN listener cannot bind', async () => {
    const occupied = createServer();
    const server = createServer();
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    try {
      const { activePort } = await listen(occupied, '0.0.0.0', false);
      await expect(listen(server, '0.0.0.0', true, { port: activePort })).rejects.toMatchObject({ code: 'EADDRINUSE' });
      expect(warn).not.toHaveBeenCalled();
    } finally {
      warn.mockRestore();
      await Promise.all([server, occupied].map((listener) => new Promise((resolve) => listener.close(resolve))));
    }
  });
});

/**
 * The desktop app embeds this server and nothing restarts it, so shutting down
 * on a single uncaught exception turned every stray socket error into "the
 * instance is unreachable until restarted". Only a sustained storm shuts down.
 */
describe('uncaught exception policy', () => {
  const setup = () => {
    const fakeProcess = new EventEmitter();
    let shutdowns = 0;
    const runtime = createServerStartupRuntime({
      process: fakeProcess,
      gracefulShutdown: () => { shutdowns += 1; },
      getSignalsAttached: () => true,
      setSignalsAttached: () => {},
      syncToHmrState: () => {},
    });
    runtime.attachProcessHandlers({ attachSignals: false });
    return { fakeProcess, shutdowns: () => shutdowns };
  };

  test('a single uncaught exception keeps the server running', () => {
    const { fakeProcess, shutdowns } = setup();
    fakeProcess.emit('uncaughtException', new Error('setTypeOfService EINVAL'));
    expect(shutdowns()).toBe(0);
  });

  test('a storm of uncaught exceptions still shuts down', () => {
    const { fakeProcess, shutdowns } = setup();
    for (let i = 0; i < 11; i += 1) {
      fakeProcess.emit('uncaughtException', new Error(`stray ${i}`));
    }
    expect(shutdowns()).toBeGreaterThan(0);
  });

  test('an unhandled rejection is logged without shutting down', () => {
    const { fakeProcess, shutdowns } = setup();
    fakeProcess.emit('unhandledRejection', new Error('late failure'), Promise.resolve());
    expect(shutdowns()).toBe(0);
  });
});

describe('broken pipe circuit breaker', () => {
  // Runs a real Node child with the same uncaughtException handler and a closed
  // stdout/stderr reader. EPIPE is emitted asynchronously on the streams, so a
  // try/catch around console.error does NOT break the recursion; only attaching
  // stream 'error' listeners does. This test fails without guardBrokenPipes().
  // The child loads the production runtime module so attachProcessHandlers()
  // itself installs guardBrokenPipes(), rather than a hand-copied guard.
  const measureBrokenPipeCpu = async (guardStreams) => {
    const childCode = `
      import http from 'node:http';
      import { createServerStartupRuntime } from ${JSON.stringify(new URL('./server-startup-runtime.ts', import.meta.url).href)};
      const runtime = createServerStartupRuntime({
        process,
        server: null,
        gracefulShutdown: () => {},
        getSignalsAttached: () => true,
        setSignalsAttached: () => {},
        syncToHmrState: () => {},
      });
      ${guardStreams ? "runtime.attachProcessHandlers({ attachSignals: false });" : ''}
      if (!${guardStreams}) {
        // Without the production guard, reproduce the same handler that only
        // catches synchronous write errors (the incorrect earlier fix).
        process.on('uncaughtException', (error) => {
          try { console.error('Uncaught Exception:', error); } catch {}
        });
      }
      const server = http.createServer((q, r) => { r.writeHead(200); r.end('ok'); });
      server.listen(0, '127.0.0.1', () => {
        process.stdout.write('READY ' + server.address().port + '\\n');
        setInterval(() => { console.log('tick ' + 'x'.repeat(512)); }, 5);
      });
    `;
    const child = spawn(process.execPath, ['--experimental-strip-types', '--input-type=module', '-e', childCode], {
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    let port = null;
    let ready = '';
    await new Promise((resolve, reject) => {
      child.stdout.once('data', (chunk) => {
        ready += chunk.toString();
        const match = ready.match(/READY (\d+)/);
        if (match) { port = Number(match[1]); resolve(); }
      });
      child.once('error', reject);
    });
    const before = Number(process.hrtime.bigint());
    child.stdout.destroy();
    child.stderr.destroy();
    await new Promise((resolve) => setTimeout(resolve, 1500));
    let alive = true;
    try { child.exitValue(); alive = false; } catch { /* still running */ }
    const readCpu = () => {
      try {
        const stat = readFileSync('/proc/' + child.pid + '/stat', 'utf8');
        const fields = stat.slice(stat.lastIndexOf(')') + 2).split(' ');
        return (Number(fields[11]) + Number(fields[12])) / 100;
      } catch { return 0; }
    };
    const cpuBefore = readCpu();
    await new Promise((resolve) => setTimeout(resolve, 500));
    const cpu = alive ? readCpu() - cpuBefore : -1;
    const state = alive ? 'alive' : 'exited';
    if (alive) child.kill('SIGKILL');
    await new Promise((resolve) => child.once('exit', resolve));
    return { port, alive, cpu, state, elapsed: Number(process.hrtime.bigint() - BigInt(before)) / 1e9 };
  };

  test('closing stdout/stderr readers without stream error listeners spins CPU', async () => {
    const result = await measureBrokenPipeCpu(false);
    expect(result.cpu).toBeGreaterThan(0.3); // ~0.5s CPU per 0.5s wall clock without a guard
  });

  test('attachProcessHandlers installs the stream error guard and stops the recursion', async () => {
    const result = await measureBrokenPipeCpu(true);
    expect(result.alive).toBe(true);
    expect(result.cpu).toBeLessThan(0.2); // <0.1s CPU per 0.5s wall clock with stream error listeners
  });
});
