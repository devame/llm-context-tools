#!/usr/bin/env node

import { existsSync, readFileSync, statSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { createConnection } from 'node:net';
import { homedir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const packageRoot = join(dirname(fileURLToPath(import.meta.url)), '..');
const jar = join(packageRoot, 'dist', 'llm-context.jar');
const args = process.argv.slice(2);

function fallback() {
  const command = existsSync(jar) ? 'java' : 'clojure';
  const cmdArgs = existsSync(jar)
    ? ['--enable-native-access=ALL-UNNAMED', '-XX:TieredStopAtLevel=1', '-jar', jar, ...args]
    : ['-M', '-m', 'llm-context.main', ...args];
  const result = spawnSync(command, cmdArgs, {
    cwd: process.cwd(),
    env: {
      ...process.env,
      LLM_CONTEXT_INSTALL_DIR: packageRoot,
    },
    stdio: 'inherit',
    shell: false,
  });
  if (result.error) {
    console.error(`Unable to launch ${command}: ${result.error.message}`);
    process.exit(1);
  }
  process.exit(result.status ?? 1);
}

function fastPathAllowed(argv) {
  let i = 0;
  let localFlag = false;
  let helpFlag = false;
  let cmd = null;
  const cmdArgs = [];
  while (i < argv.length) {
    const a = argv[i];
    if (a === '-C' || a === '--project') {
      if (i + 1 >= argv.length) return false;
      i += 2;
    } else if (a === '--local') {
      localFlag = true;
      i += 1;
    } else if (a === '--global' || a === '--no-autostart' || a === '-q' || a === '--quiet') {
      i += 1;
    } else if (a === '--repo-id') {
      if (i + 1 >= argv.length) return false;
      i += 2;
    } else if (a === '-h' || a === '--help') {
      helpFlag = true;
      i += 1;
    } else if (cmd === null) {
      cmd = a;
      i += 1;
    } else {
      cmdArgs.push(a);
      i += 1;
    }
  }
  if (localFlag) return false;
  const effCmd = helpFlag || cmd === null ? 'help' : cmd;
  const subcmd = cmdArgs.length > 0 ? cmdArgs[0] : null;
  if (['help', 'version', 'query', 'context', 'stats', 'entry-points', 'side-effects'].includes(effCmd)) {
    return true;
  }
  if (effCmd === 'export' || effCmd === 'summary') {
    return !cmdArgs.some((x) => x === '--output' || x === '-o' || x.startsWith('--output='));
  }
  if (effCmd === 'semantic') {
    return [null, 'status', 'failures', 'dirty'].includes(subcmd) && !cmdArgs.includes('--watch');
  }
  if (effCmd === 'service') {
    return [null, 'status'].includes(subcmd);
  }
  return false;
}

function resolveRuntimeDir() {
  const rtEnv = (process.env.LLM_CONTEXT_RUNTIME_DIR || '').trim();
  if (rtEnv) return resolve(rtEnv);
  const xdgRt = (process.env.XDG_RUNTIME_DIR || '').trim();
  if (xdgRt) return join(resolve(xdgRt), 'llm-context');
  if (process.platform === 'win32') {
    const base = (process.env.LOCALAPPDATA || '').trim() || homedir();
    return join(resolve(base), 'llm-context', 'state');
  }
  return join(homedir(), '.local', 'state', 'llm-context');
}

function extractEdnString(text, keyRegex) {
  const m = text.match(new RegExp(`${keyRegex}\\s+"([^"\\\\]*(?:\\\\.[^"\\\\]*)*)"`));
  return m ? JSON.parse(`"${m[1]}"`) : null;
}

function sendCliFast(connectOpts, payload) {
  return new Promise((resolvePromise, rejectPromise) => {
    const sock = createConnection(connectOpts);
    const chunks = [];
    let settled = false;
    const finishErr = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      sock.destroy();
      rejectPromise(err);
    };
    const timer = setTimeout(() => {
      const err = new Error('Global daemon request timed out after 30000 ms');
      err.isTimeout = true;
      finishErr(err);
    }, 30000);
    sock.on('connect', () => {
      sock.write(payload);
    });
    sock.on('data', (chunk) => {
      const nl = chunk.indexOf(0x0a);
      if (nl !== -1) {
        chunks.push(chunk.subarray(0, nl));
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          sock.destroy();
          resolvePromise(Buffer.concat(chunks).toString('utf8'));
        }
      } else {
        chunks.push(chunk);
      }
    });
    sock.on('end', () => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        sock.destroy();
        resolvePromise(Buffer.concat(chunks).toString('utf8'));
      }
    });
    sock.on('error', finishErr);
  });
}

async function main() {
  if (!existsSync(jar)) return fallback();
  if (process.env.LLM_CONTEXT_NO_FAST_PATH === '1') return fallback();
  if ((process.env.LLM_CONTEXT_MODE || '').trim().toLowerCase() === 'local') return fallback();
  if (!fastPathAllowed(args)) return fallback();

  let resp;
  try {
    const descPath = join(resolveRuntimeDir(), 'service.edn');
    const text = readFileSync(descPath, 'utf8');
    const isUnix = /:transport\s+:unix\b/.test(text);
    const isTcp = /:transport\s+:tcp\b/.test(text);
    if (!isUnix && !isTcp) return fallback();

    const mPv = text.match(/:protocol-version\s+(\d+)/);
    const mSa = text.match(/:started-at\s+(\d+)/);
    const mPid = text.match(/:pid\s+(\d+)/);
    const mJm = text.match(/:jar-mtime\s+(\d+)/);
    const token = extractEdnString(text, ':token');
    if (!mPv || !mSa || !mPid || !token) return fallback();
    if (Number(mPv[1]) !== 2) return fallback();

    const jarMtime = Math.trunc(statSync(jar).mtimeMs);
    if (mJm && Number(mJm[1]) !== jarMtime) return fallback();
    if (jarMtime > Number(mSa[1])) return fallback();

    const dataEnv = (process.env.LLM_CONTEXT_DATA_DIR || '').trim();
    if (dataEnv) {
      const descDataDir = extractEdnString(text, ':data-dir');
      if (!descDataDir || resolve(descDataDir) !== resolve(dataEnv)) return fallback();
    }

    process.kill(Number(mPid[1]), 0);

    let connectOpts;
    if (isUnix) {
      const sockPath = extractEdnString(text, '(?::socket-path|:socket)');
      if (!sockPath) return fallback();
      connectOpts = { path: sockPath };
    } else {
      const host = extractEdnString(text, ':host') || '127.0.0.1';
      const mPort = text.match(/:port\s+(\d+)/);
      if (!mPort) return fallback();
      connectOpts = { host, port: Number(mPort[1]) };
    }

    const payload =
      `{:op :cli-fast :protocol-version 2 :token ${JSON.stringify(token)}` +
      ` :cwd ${JSON.stringify(process.cwd())}` +
      ` :args [${args.map((x) => JSON.stringify(x)).join(' ')}]}\n`;
    const raw = await sendCliFast(connectOpts, payload);
    resp = JSON.parse(raw);
  } catch (err) {
    if (err && err.isTimeout) {
      process.stderr.write('Global daemon request timed out after 30000 ms\n');
      process.exitCode = 1;
      return;
    }
    return fallback();
  }

  if (!resp || resp.fallback || !Object.hasOwn(resp, 'exit-code')) {
    return fallback();
  }
  if (resp.stdout) process.stdout.write(resp.stdout);
  if (resp.stderr) {
    process.stderr.write(resp.stderr);
  } else if (resp.error) {
    process.stderr.write(`${String(resp.error)}\n`);
  }
  process.exitCode = Number(resp['exit-code']);
}

main();
