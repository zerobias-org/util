import { describe, it, beforeEach, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { createServer, get } from 'node:http';
import type { Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { buffer } from 'node:stream/consumers';
import { startNpmRouterProcess, startNpmRouterServer } from '../../lib/env/npmRouter.js';
import type { NpmRouterServer } from '../../lib/env/npmRouter.js';

interface Seen { method?: string; url?: string; authorization?: string; body: string }
interface Fake { url: string; seen: Seen[]; server: Server }

/** A registry on loopback that records what reaches it and answers with `reply(itsOwnUrl)`. */
async function fakeRegistry(reply: (self: string) => string): Promise<Fake> {
  const fake: Fake = { url: '', seen: [], server: createServer() };
  fake.server.on('request', (req, res) => {
    void buffer(req).then((body) => {
      fake.seen.push({ method: req.method, url: req.url, authorization: req.headers.authorization, body: body.toString() });
      res.writeHead(200, { 'content-type': 'application/json' }).end(reply(fake.url));
    });
  });
  await new Promise<void>((resolve) => {
    fake.server.listen(0, '127.0.0.1', resolve);
  });
  fake.url = `http://127.0.0.1:${(fake.server.address() as AddressInfo).port}`;
  return fake;
}

const close = (fake: Fake): void => {
  fake.server.close();
  fake.server.closeAllConnections();
};

const packument = (registry: string): string => JSON.stringify({
  name: '@zerobias-org/zbb',
  versions: { '1.0.20': { dist: { tarball: `${registry}/@zerobias-org/zbb/-/zbb-1.0.20.tgz` } } },
});

describe('npm router', () => {
  let envRegistry: Fake;
  let npmjs: Fake;
  let router: NpmRouterServer;

  beforeEach(async () => {
    envRegistry = await fakeRegistry(packument);
    npmjs = await fakeRegistry(() => '{"name":"semver"}');
    router = await startNpmRouterServer({ upstream: envRegistry.url, token: 'ci-key', npmjs: npmjs.url });
  });

  afterEach(() => {
    router.close();
    close(envRegistry);
    close(npmjs);
  });

  it('listens on loopback', () => {
    assert.match(router.url, /^http:\/\/127\.0\.0\.1:\d+\/$/);
    assert.equal(router.url, `http://127.0.0.1:${router.port}/`);
  });

  it("sends a ZeroBias package to the environment's registry with the key, its download URLs put on pkg.zerobias.org", async () => {
    const res = await fetch(`${router.url}@zerobias-org%2fzbb`);
    assert.equal(res.status, 200);
    assert.equal(await res.text(), packument('https://pkg.zerobias.org'));
    assert.deepEqual(envRegistry.seen, [{ method: 'GET', url: '/@zerobias-org%2fzbb', authorization: 'Bearer ci-key', body: '' }]);
    assert.deepEqual(npmjs.seen, []);
  });

  it('sends every other package and npm audit to npmjs as they are, without the key', async () => {
    for (const path of ['semver', '@types%2fexpress', 'semver/-/semver-7.7.1.tgz']) {
      assert.equal(await (await fetch(`${router.url}${path}`)).text(), '{"name":"semver"}');
    }
    await fetch(`${router.url}-/npm/v1/security/advisories/bulk`, { method: 'POST', body: '{"semver":["7.7.1"]}' });
    assert.deepEqual(npmjs.seen.map(({ method, url, authorization, body }) => [method, url, authorization, body]), [
      ['GET', '/semver', undefined, ''],
      ['GET', '/@types%2fexpress', undefined, ''],
      ['GET', '/semver/-/semver-7.7.1.tgz', undefined, ''],
      ['POST', '/-/npm/v1/security/advisories/bulk', undefined, '{"semver":["7.7.1"]}'],
    ]);
    assert.deepEqual(envRegistry.seen, []);
  });

  it('refuses writes, and requests addressed to another host', async () => {
    assert.equal((await fetch(`${router.url}@zerobias-org%2fzbb`, { method: 'PUT', body: '{}' })).status, 405);
    // fetch won't set Host: a DNS-rebound page's requests carry its own host name.
    const status = await new Promise((resolve) => {
      get(`${router.url}@zerobias-org%2fzbb`, { headers: { host: 'rebound.example' } }, (res) => resolve(res.resume().statusCode));
    });
    assert.equal(status, 403);
    assert.deepEqual([...envRegistry.seen, ...npmjs.seen], []);
  });

  it('sends the ZeroBias scopes without a key when it has none', async () => {
    const keyless = await startNpmRouterServer({ upstream: envRegistry.url, npmjs: npmjs.url });
    try {
      await fetch(`${keyless.url}@zerobias-org%2fzbb`);
      assert.equal(envRegistry.seen[0]?.authorization, undefined);
    } finally {
      keyless.close();
    }
  });

  it('answers 502 when the registry is unreachable', async () => {
    close(npmjs);
    assert.equal((await fetch(`${router.url}semver`)).status, 502);
  });

  it('takes the port asked for, and any free one when that is taken', async () => {
    const second = await startNpmRouterServer({ upstream: envRegistry.url, port: router.port });
    try {
      assert.notEqual(second.port, router.port);
    } finally {
      second.close();
    }
  });
});

describe('npm router process', () => {
  it('routes from a process of its own, and stops when closed', async () => {
    const envRegistry = await fakeRegistry(packument);
    const npmjs = await fakeRegistry(() => '{"name":"semver"}');
    const router = await startNpmRouterProcess({ upstream: envRegistry.url, token: 'ci-key', npmjs: npmjs.url });
    try {
      assert.equal(await (await fetch(`${router.url}@zerobias-org%2fzbb`)).text(), packument('https://pkg.zerobias.org'));
      assert.equal(await (await fetch(`${router.url}semver`)).text(), '{"name":"semver"}');
      assert.equal(envRegistry.seen[0]?.authorization, 'Bearer ci-key');
    } finally {
      router.close();
      close(envRegistry);
      close(npmjs);
    }
    await assert.rejects(async () => {
      for (let i = 0; i < 50; i += 1) {
        await fetch(`${router.url}semver`);
        await new Promise(resolve => setTimeout(resolve, 100));
      }
    });
  });
});
