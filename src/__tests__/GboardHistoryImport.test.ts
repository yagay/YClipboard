import { importGboardTexts } from '@/services/gboard/importHistory';

it('imports selected unique texts only, preserves existing hash records and does not normalize content', async () => {
  const add = jest.fn(async () => {});
  const result = await importGboardTexts(['same', 'same', 'new', ' new ', ' ', 'x'.repeat(4001)], {
    hash: async (text) => 'SHA:' + text,
    exists: async (hash) => hash === 'SHA:same',
    add,
  });
  expect(result).toEqual({ added: 2, duplicate: 2, skipped: 2 });
  expect(add.mock.calls).toEqual([
    ['new', 'SHA:new'],
    [' new ', 'SHA: new '],
  ]);
});

it('never imports more than the bounded requested batch or touches invalid hashes', async () => {
  const add = jest.fn(async () => {});
  const result = await importGboardTexts(
    Array.from({ length: 50 }, (_, i) => String(i)),
    {
      hash: async (text) => (text === '0' ? '' : text),
      exists: async () => false,
      add,
    }
  );
  expect(result).toEqual({ added: 29, duplicate: 0, skipped: 1 });
  expect(add).toHaveBeenCalledTimes(29);
});
