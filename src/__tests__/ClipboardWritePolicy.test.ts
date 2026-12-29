import { writeTextWithProviders } from '../services/clipboard/ClipboardWritePolicy';

test('uses selected privileged provider exactly once when successful', async () => {
  const privileged = jest.fn().mockResolvedValue('ok');
  const native = jest.fn();
  await writeTextWithProviders(['root', 'lsposed', 'native'], 'text', privileged, native);
  expect(privileged.mock.calls).toEqual([['root', 'text']]);
  expect(native).not.toHaveBeenCalled();
});

test('falls back only when the first transport is definitely unavailable', async () => {
  const privileged = jest.fn().mockResolvedValueOnce('unavailable').mockResolvedValueOnce('ok');
  const native = jest.fn();
  await writeTextWithProviders(['lsposed', 'root', 'native'], 'text', privileged, native);
  expect(privileged.mock.calls).toEqual([
    ['lsposed', 'text'],
    ['root', 'text'],
  ]);
  expect(native).not.toHaveBeenCalled();
});

test('does not repeat an unconfirmed write across providers', async () => {
  const privileged = jest.fn().mockResolvedValue('failed');
  const native = jest.fn();
  await expect(
    writeTextWithProviders(['root', 'lsposed', 'native'], 'text', privileged, native)
  ).rejects.toThrow();
  expect(privileged).toHaveBeenCalledTimes(1);
  expect(native).not.toHaveBeenCalled();
});

test('uses ordinary Android writes without introducing new privileged access', async () => {
  const privileged = jest.fn();
  const native = jest.fn();
  await writeTextWithProviders(['shizuku', 'native'], 'text', privileged, native);
  expect(privileged).not.toHaveBeenCalled();
  expect(native).toHaveBeenCalledWith('text');
});

test('ordinary Android rejection is not reported as successful', async () => {
  await expect(
    writeTextWithProviders(['native'], 'text', jest.fn(), jest.fn().mockResolvedValue(false))
  ).rejects.toThrow('Android clipboard write rejected');
});
