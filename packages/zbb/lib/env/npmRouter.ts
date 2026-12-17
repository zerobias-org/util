/**
 * The npm registry zbb puts in front of npm for a non-prod ZB_ENV.
 *
 * A ci, qa or uat ZB_TOKEN is that environment's key, and only that
 * environment's Verdaccio takes it. That Verdaccio serves only the ZeroBias
 * scopes, so npm can't use it as its default registry (every public lookup
 * gets 403). Nor can npm send just the scopes there and keep npmjs as the
 * default: a lockfile's pkg.zerobias.org downloads only ever follow the
 * default registry (`replace-registry-host`). So npm talks to this router on
 * loopback instead. The ZeroBias scopes go to the environment's registry with
 * the key, everything else goes to npmjs, and the environment's download URLs
 * come back on pkg.zerobias.org, so lockfiles keep the host every environment
 * serves. It only reads: nothing is published through it.
 *
 * zbb runs it in a process of its own (npmRouterMain.ts), so it keeps
 * answering while zbb waits on a synchronous child such as `zbb stack add`'s
 * npm, and stops with zbb.
 */

import { spawn } from 'node:child_process';
import { createServer } from 'node:http';
import type { IncomingMessage, ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import { extname } from 'node:path';
import { Readable } from 'node:stream';
import { buffer } from 'node:stream/consumers';
import { pipeline } from 'node:stream/promises';
import type { ReadableStream } from 'node:stream/web';
import { fileURLToPath } from 'node:url';

/** The host lockfiles keep. Kept here so this module stands alone in the router process. */
const CANONICAL_HOST = 'pkg.zerobias.org';
const NPMJS = 'https://registry.npmjs.org';
/** The scopes the ZeroBias registries serve. Keep in step with zbEnv.ts' ZEROBIAS_SCOPES. */
const ZEROBIAS_SCOPES = ['@zerobias-org', '@zerobias-com', '@auditlogic', '@auditmation', '@devsupply'];
/** What npm sends that the registry needs (npm gzips the audit body). npm's own Authorization is never passed on. */
const FORWARDED_REQUEST_HEADERS = [
  'accept', 'content-encoding', 'content-type', 'if-modified-since', 'if-none-match', 'npm-command', 'user-agent',
];
/** Headers about the upstream connection, or about a body the router decodes or rewrites. */
const DROPPED_RESPONSE_HEADERS = new Set(['connection', 'content-encoding', 'content-length', 'keep-alive', 'transfer-encoding']);
const TEXT = { 'content-type': 'text/plain' };
/** How long zbb waits for the router process to listen. */
const START_TIMEOUT_MS = 15_000;

export interface NpmRouterOptions {
  /** The environment's registry, such as `https://ci.pkg.zerobias.org`. */
  readonly upstream: string;
  /** The environment's key, sent to `upstream` only. Without one the ZeroBias scopes go unauthenticated. */
  readonly token?: string;
  /** The port to listen on. 0, or a port that is taken, gets a free one. */
  readonly port?: number;
  /** Where every other package goes: npmjs. Tests point it elsewhere. */
  readonly npmjs?: string;
}

export interface NpmRouterServer {
  /** `http://127.0.0.1:<port>/`: what npm's registry settings point at. */
  readonly url: string;
  readonly port: number;
  close(): void;
}

/** Whether `path` (as npm requests it, possibly percent-encoded) names a package in a ZeroBias scope. */
function isZerobiasPath(path: string): boolean {
  let decoded = path;
  try {
    decoded = decodeURIComponent(path);
  } catch {
    // Not valid percent-encoding: match it as sent.
  }
  return ZEROBIAS_SCOPES.some(scope => decoded.startsWith(`/${scope}/`));
}

/** Listen on `port` on loopback, or on a free port when that one is taken. */
async function listen(server: ReturnType<typeof createServer>, port: number): Promise<void> {
  const attempt = (p: number): Promise<void> => new Promise<void>((resolve, reject) => {
    const onError = (err: Error): void => {
      server.off('listening', onListening);
      reject(err);
    };
    const onListening = (): void => {
      server.off('error', onError);
      resolve();
    };
    server.once('error', onError);
    server.once('listening', onListening);
    server.listen(p, '127.0.0.1');
  });
  try {
    await attempt(port);
  } catch (err) {
    if (port === 0 || (err as NodeJS.ErrnoException).code !== 'EADDRINUSE') throw err;
    await attempt(0);
  }
}

/** Start the router in this process. zbb itself runs it through {@link startNpmRouterProcess}. */
export async function startNpmRouterServer(options: NpmRouterOptions): Promise<NpmRouterServer> {
  const upstream = options.upstream.replace(/\/+$/, '');
  const npmjs = (options.npmjs ?? NPMJS).replace(/\/+$/, '');
  let host = '';

  const route = async (req: IncomingMessage, res: ServerResponse): Promise<void> => {
    // A page open in a browser on this machine can reach loopback too: answer only requests addressed to the router.
    if (req.headers.host !== host) {
      res.writeHead(403, TEXT).end('The zbb npm router only answers npm.\n');
      return;
    }
    const path = req.url ?? '/';
    const method = req.method ?? 'GET';
    const zerobias = isZerobiasPath(path);
    // npm audit posts to npmjs. Every other write (publish, unpublish, login) goes to a registry directly.
    const audit = method === 'POST' && !zerobias && path.startsWith('/-/npm/v1/security/');
    if (method !== 'GET' && method !== 'HEAD' && !audit) {
      res.writeHead(405, TEXT).end('The zbb npm router only reads.\n');
      return;
    }
    const headers: Record<string, string> = {};
    for (const name of FORWARDED_REQUEST_HEADERS) {
      const value = req.headers[name];
      if (typeof value === 'string') headers[name] = value;
    }
    if (zerobias && options.token) headers.authorization = `Bearer ${options.token}`;
    const up = await fetch(`${zerobias ? upstream : npmjs}${path}`, {
      method,
      headers,
      body: audit ? new Uint8Array(await buffer(req)) : undefined,
    });
    const out: Record<string, string> = {};
    up.headers.forEach((value, name) => {
      if (!DROPPED_RESPONSE_HEADERS.has(name)) out[name] = value;
    });
    if (zerobias && up.headers.get('content-type')?.includes('json')) {
      // The environment's registry hands out download URLs on its own host: put them on the canonical one.
      res.writeHead(up.status, out).end((await up.text()).split(`${upstream}/`).join(`https://${CANONICAL_HOST}/`));
    } else if (up.body) {
      res.writeHead(up.status, out);
      await pipeline(Readable.fromWeb(up.body as ReadableStream), res);
    } else {
      res.writeHead(up.status, out).end();
    }
  };

  const server = createServer((req, res) => {
    route(req, res).catch(() => {
      if (res.headersSent) res.destroy();
      else res.writeHead(502, TEXT).end('The zbb npm router could not reach the registry.\n');
    });
  });
  await listen(server, options.port ?? 0);
  const port = (server.address() as AddressInfo).port;
  host = `127.0.0.1:${port}`;
  return {
    url: `http://${host}/`,
    port,
    close: () => {
      server.close();
      server.closeAllConnections();
    },
  };
}

/** The router process' entry point: the .ts file under tsx (tests), the .js next to this one once compiled. */
const ROUTER_MAIN = fileURLToPath(new URL(`./npmRouterMain${extname(fileURLToPath(import.meta.url))}`, import.meta.url));

/** The first line `stream` prints, or a rejection after `timeoutMs` or when it ends first. */
function firstLine(stream: NodeJS.ReadableStream, timeoutMs: number): Promise<string> {
  return new Promise((resolve, reject) => {
    let text = '';
    const timer = setTimeout(() => finish(new Error(`no answer within ${timeoutMs / 1000}s`)), timeoutMs);
    const onData = (chunk: Buffer | string): void => {
      text += chunk.toString();
      const end = text.indexOf('\n');
      if (end >= 0) finish(null, text.slice(0, end));
    };
    const onEnd = (): void => finish(new Error('it exited before listening'));
    const finish = (err: Error | null, line?: string): void => {
      clearTimeout(timer);
      stream.off('data', onData);
      stream.off('end', onEnd);
      if (err) reject(err);
      else resolve(line ?? '');
    };
    stream.on('data', onData);
    stream.on('end', onEnd);
  });
}

/**
 * Start the router in a process of its own, which stops when this one exits
 * (or is killed: it watches its parent). Resolves once it listens.
 */
export async function startNpmRouterProcess(options: NpmRouterOptions): Promise<NpmRouterServer> {
  const loader = ROUTER_MAIN.endsWith('.ts') ? ['--import', 'tsx/esm'] : [];
  const child = spawn(process.execPath, [...loader, ROUTER_MAIN], { stdio: ['pipe', 'pipe', 'inherit'] });
  child.stdin.end(JSON.stringify(options));
  let port: number;
  try {
    const answer: unknown = JSON.parse(await firstLine(child.stdout, START_TIMEOUT_MS));
    port = typeof answer === 'object' && answer !== null && 'port' in answer && typeof answer.port === 'number'
      ? answer.port
      : NaN;
    if (!Number.isInteger(port)) throw new Error(`it answered ${JSON.stringify(answer)}`);
  } catch (err) {
    child.kill();
    throw new Error(`zbb: the npm router for ${options.upstream} did not start: ${(err as Error).message}`);
  }
  child.stdout.destroy();
  child.unref();
  const stop = (): void => {
    if (child.exitCode === null && child.signalCode === null) child.kill();
  };
  process.once('exit', stop);
  return {
    url: `http://127.0.0.1:${port}/`,
    port,
    close: () => {
      process.off('exit', stop);
      stop();
    },
  };
}
