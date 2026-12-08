/* eslint-disable */
/**
 * No secret value in a log line, at any level.
 *
 * `FileNode.setValue` logged the whole secret at debug ("Updating secret at file.x to {"apiToken":
 * "ghp_..."}"), and a node running with debug logging wrote a GitHub token into node.log. Log lines
 * may name keys; they never carry values.
 */
import { expect } from 'chai';
import os from 'node:os';
import path from 'node:path';
import { mkdtemp, rm } from 'fs/promises';
import * as process from 'process';
import { SecretsManagerImpl } from '../../src/SecretsManagerImpl.js';
import { describeSecret, logger } from '../../src/common.js';

const TOKEN = 'ghp_DoNotLogThisTokenEver0123456789';

describe('Secret values in logs', function () {
  this.timeout(20000);

  describe('describeSecret', () => {
    it('shows keys and leaf types, never values', () => {
      const shown = describeSecret({ apiToken: TOKEN, oauth: { refreshToken: 'r-secret', expiresIn: 3600 }, scopes: ['a', 'b'] });
      expect(shown).to.equal('{apiToken,oauth:{refreshToken,expiresIn},scopes}');
      expect(describeSecret(TOKEN)).to.equal('<string>');
      expect(describeSecret(42)).to.equal('<number>');
      expect(describeSecret(undefined)).to.equal('undefined');
      expect(describeSecret(['x'])).to.equal('[1 item(s)]');
    });
  });

  describe('a file secret write', () => {
    let secretRoot: string;
    let previousSecretRoot: string | undefined;
    let previousDisableExternal: string | undefined;
    const lines: string[] = [];
    const originals: Record<string, (...args: unknown[]) => unknown> = {};

    before(async () => {
      previousSecretRoot = process.env.FILE_SECRET_ROOT;
      previousDisableExternal = process.env.HUB_DISABLE_EXTERNAL_PROVIDERS;
      secretRoot = await mkdtemp(path.join(os.tmpdir(), 'secrets-manager-logging-'));
      process.env.FILE_SECRET_ROOT = secretRoot;
      process.env.HUB_DISABLE_EXTERNAL_PROVIDERS = 'true';
      const target = logger as unknown as Record<string, (...args: unknown[]) => unknown>;
      for (const level of ['trace', 'debug', 'info', 'warn', 'warning', 'error']) {
        if (typeof target[level] !== 'function') continue;
        originals[level] = target[level];
        target[level] = (...args: unknown[]) => { lines.push(args.map(String).join(' ')); };
      }
    });

    after(async () => {
      const target = logger as unknown as Record<string, (...args: unknown[]) => unknown>;
      for (const [level, fn] of Object.entries(originals)) target[level] = fn;
      if (previousSecretRoot === undefined) delete process.env.FILE_SECRET_ROOT;
      else process.env.FILE_SECRET_ROOT = previousSecretRoot;
      if (previousDisableExternal === undefined) delete process.env.HUB_DISABLE_EXTERNAL_PROVIDERS;
      else process.env.HUB_DISABLE_EXTERNAL_PROVIDERS = previousDisableExternal;
      await rm(secretRoot, { recursive: true, force: true });
    });

    it('logs the keys it wrote and not the token', async () => {
      const secrets = new SecretsManagerImpl();
      await secrets.init();
      lines.length = 0;

      await secrets.setValue('file.connection1', { apiToken: TOKEN });
      await secrets.setValue('file.connection1.refresh', TOKEN);

      expect(await secrets.getValue('file.connection1.apiToken')).to.equal(TOKEN);
      expect(lines.length, 'the write was logged at all').to.be.greaterThan(0);
      for (const line of lines) expect(line).to.not.contain(TOKEN);
      expect(lines.join('\n')).to.contain('apiToken');
    });
  });
});
