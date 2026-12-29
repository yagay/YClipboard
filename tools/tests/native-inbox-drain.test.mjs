import { test } from 'node:test';
import assert from 'node:assert/strict';
import { drainInboxBatches } from '../../src/services/sync/NativeInboxDrain.ts';

test('drains more than one native page without losing FIFO order', async () => {
  const rows = Array.from({ length: 19 }, (_, id) => ({ id: String(id) }));
  const saved = [];
  await drainInboxBatches({
    read: async () => rows.slice(0, 8),
    persist: async (row) => {
      saved.push(row.id);
    },
    ack: async (id) => {
      assert.equal(rows.shift()?.id, id);
      return true;
    },
  });
  assert.deepEqual(
    saved,
    Array.from({ length: 19 }, (_, id) => String(id))
  );
});

test('preserves a record after failed history persistence and does not ack later records', async () => {
  const rows = [{ id: '1' }, { id: '2' }];
  const acknowledged = [];
  await assert.rejects(
    drainInboxBatches({
      read: async () => rows,
      persist: async () => {
        throw new Error('storage temporarily unavailable');
      },
      ack: async (id) => {
        acknowledged.push(id);
        return true;
      },
    }),
    /temporarily unavailable/
  );
  assert.deepEqual(acknowledged, []);
});

test('stops after an acknowledgement failure instead of replaying the same page', async () => {
  const saved = [];
  await drainInboxBatches({
    read: async () => [{ id: '1' }, { id: '2' }],
    persist: async (row) => {
      saved.push(row.id);
    },
    ack: async () => false,
  });
  assert.deepEqual(saved, ['1']);
});
