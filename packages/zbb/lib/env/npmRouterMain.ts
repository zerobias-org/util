/**
 * The npm router process zbb starts for a non-prod ZB_ENV (see npmRouter.ts).
 * It reads its options as one JSON object on stdin, prints `{"port": N}` once
 * it listens, and exits when zbb does: zbb stops it on exit, and it checks
 * every two seconds that zbb is still its parent, for when zbb was killed.
 */

import { buffer } from 'node:stream/consumers';
import { startNpmRouterServer } from './npmRouter.js';
import type { NpmRouterOptions } from './npmRouter.js';

/** The options zbb sent, checked field by field. */
function parseOptions(text: string): NpmRouterOptions {
  const value: unknown = JSON.parse(text);
  if (typeof value !== 'object' || value === null || !('upstream' in value) || typeof value.upstream !== 'string') {
    throw new Error('npm router: options need an upstream');
  }
  const options: { upstream: string; token?: string; port?: number; npmjs?: string } = { upstream: value.upstream };
  if ('token' in value && typeof value.token === 'string' && value.token) options.token = value.token;
  if ('port' in value && typeof value.port === 'number') options.port = value.port;
  if ('npmjs' in value && typeof value.npmjs === 'string') options.npmjs = value.npmjs;
  return options;
}

const parent = process.ppid;
const server = await startNpmRouterServer(parseOptions((await buffer(process.stdin)).toString()));
process.stdout.write(`${JSON.stringify({ port: server.port })}\n`);
setInterval(() => {
  if (process.ppid !== parent) process.exit(0);
}, 2_000);
