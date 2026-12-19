import { providerOrder, runProviders } from '../services/clipboard/ProviderPolicy';

test('manual choice is strict and fallback uses only authorized legacy settings', () => {
  expect(providerOrder({ clipboardAccessMode: 'root' })).toEqual(['root']);
  expect(
    providerOrder({
      clipboardAccessMode: 'lsposed',
      clipboardFallback: true,
      enableShizukuClipboard: true,
    })
  ).toEqual(['lsposed', 'shizuku', 'native']);
  expect(providerOrder({ clipboardAccessMode: 'auto' })).toEqual(['native']);
});
test('a blocked or empty clipboard never falls through', async () => {
  const read = jest.fn().mockResolvedValue({ status: 'blocked' });
  expect(await runProviders(['root', 'native'], read, jest.fn(), '')).toBe('');
  expect(read).toHaveBeenCalledTimes(1);
  read.mockClear().mockResolvedValue({ status: 'ok', value: '' });
  expect(await runProviders(['root', 'native'], read, jest.fn(), 'empty')).toBe('');
  expect(read).toHaveBeenCalledTimes(1);
});
test('only unavailable providers fall through and results are reported', async () => {
  const read = jest
    .fn()
    .mockRejectedValueOnce(new Error('no permission'))
    .mockResolvedValueOnce({ status: 'ok', value: 'test' });
  const report = jest.fn();
  expect(await runProviders(['lsposed', 'native'], read, report, '')).toBe('test');
  expect(report.mock.calls).toEqual([
    ['lsposed', 'unavailable'],
    ['native', 'ok'],
  ]);
});

test('automatic privileged priority is explicit and ordered', () => {
  expect(
    providerOrder({
      clipboardAccessMode: 'auto',
      clipboardAutoPriority: 'lsposed-first',
      enableShizukuClipboard: true,
    })
  ).toEqual(['lsposed', 'root', 'shizuku', 'native']);
  expect(
    providerOrder({ clipboardAccessMode: 'native', clipboardAutoPriority: 'root-first' })
  ).toEqual(['native']);
});

test('explicit native never falls back to privileged legacy settings', () => {
  expect(
    providerOrder({
      clipboardAccessMode: 'native',
      clipboardFallback: true,
      enableShizukuClipboard: true,
      enableClipboardOverlay: true,
    })
  ).toEqual(['native']);
});

test('explicit native-only backup ignores previous Mobile switches without modifying original mode', () => {
  const config = {
    clipboardFallback: true,
    clipboardFallbackMethod: 'native' as const,
    enableShizukuClipboard: true,
    enableClipboardOverlay: true,
  };
  expect(providerOrder({ ...config, clipboardAccessMode: 'root' })).toEqual(['root', 'native']);
  expect(
    providerOrder({ ...config, clipboardAccessMode: 'lsposed', clipboardFallback: false })
  ).toEqual(['lsposed']);
  expect(providerOrder({ ...config, clipboardAccessMode: 'legacy' })).toEqual([
    'shizuku',
    'overlay',
    'native',
  ]);
});

test('backup choices never repeat the selected primary method', () => {
  const config = { clipboardFallback: true, clipboardFallbackMethod: 'shizuku-overlay' as const };
  expect(providerOrder({ ...config, clipboardAccessMode: 'shizuku' })).toEqual([
    'shizuku',
    'overlay',
    'native',
  ]);
  expect(providerOrder({ ...config, clipboardAccessMode: 'overlay' })).toEqual([
    'overlay',
    'shizuku',
    'native',
  ]);
  expect(
    providerOrder({ ...config, clipboardAccessMode: 'auto', clipboardAutoPriority: 'root-first' })
  ).toEqual(['root', 'lsposed', 'shizuku', 'overlay', 'native']);
});
