import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

import { publishTagFor } from '../lib/registry/commands.js';

// npm 11 refuses `npm publish` of a prerelease without --tag; zbb's local-registry
// publish of a dev-loop `-iter.<ts>` version must therefore name one.
describe('publishTagFor', () => {
  it('leaves a release on npm\'s default tag', () => {
    assert.equal(publishTagFor('1.8.0'), undefined);
    assert.equal(publishTagFor('1.8.0+build.5'), undefined);
  });

  it('tags a prerelease by its first identifier', () => {
    assert.equal(publishTagFor('1.8.0-iter.1796070113'), 'iter');
    assert.equal(publishTagFor('2.0.0-rc.1'), 'rc');
    assert.equal(publishTagFor('2.0.0-beta'), 'beta');
    assert.equal(publishTagFor('2.0.0-alpha.1+sha.abc'), 'alpha');
  });

  it('never uses a numeric identifier as a tag (npm would read it as a version)', () => {
    assert.equal(publishTagFor('1.0.0-1'), 'pre');
    assert.equal(publishTagFor('1.0.0-0.3.7'), 'pre');
  });
});
