import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  AutoUploadOutbox,
  pendingUploadDecision,
} from '../../src/services/sync/AutoUploadOutbox.ts';

function storage() {
  let entry = null;
  return {
    get: async () => entry,
    set: async (value) => {
      entry = value;
    },
    clear: async () => {
      entry = null;
    },
  };
}

const first = { id: '1', serverKey: 'a', historyHash: 'first', baseline: 'old', createdAt: 10 };
const second = { ...first, id: '2', historyHash: 'second' };

test('a fresh runtime recovers the latest intent and an old ack cannot remove it', async () => {
  const store = storage();
  const queue = new AutoUploadOutbox(store);
  await queue.replace(first);
  await queue.replace(second);
  await queue.ack('1');
  assert.deepEqual(await new AutoUploadOutbox(store).read(), second);
  await queue.ack('2');
  assert.equal(await queue.read(), null);
});

test('account switches, invalid ages and fresher remote content cannot replay a delayed upload', () => {
  assert.equal(pendingUploadDecision(first, 'b', 11, 'old'), 'discard');
  assert.equal(pendingUploadDecision(first, 'a', 9, 'old'), 'discard');
  assert.equal(pendingUploadDecision(first, 'a', 900011, 'old'), 'discard');
  assert.equal(pendingUploadDecision(first, 'a', 11, 'newer'), 'discard');
  assert.equal(pendingUploadDecision(first, 'a', 11, 'first'), 'settled');
  assert.equal(pendingUploadDecision(first, 'a', 11, 'old'), 'send');
  assert.equal(pendingUploadDecision({ ...first, baseline: '' }, 'a', 11, ''), 'discard');
});
