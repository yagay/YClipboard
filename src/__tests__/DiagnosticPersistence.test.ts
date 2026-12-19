import {
  recordDiagnostic,
  flushDiagnosticEvents,
  resetDiagnosticWrites,
  traceDiagnostic,
} from '@/utils/DiagnosticEvents';

const mockFiles = new Map<string, string>();
jest.mock('expo-file-system', () => {
  class MockFile {
    name: string;
    constructor(_dir: unknown, name: string) {
      this.name = name;
    }
    get exists() {
      return mockFiles.has(this.name);
    }
    get size() {
      return mockFiles.get(this.name)?.length ?? 0;
    }
    delete() {
      mockFiles.delete(this.name);
    }
    write(line: string, options?: { append?: boolean }) {
      mockFiles.set(this.name, (options?.append ? (mockFiles.get(this.name) ?? '') : '') + line);
    }
  }
  class MockDirectory {
    exists = true;
    list() {
      return [...mockFiles.keys()].map((name) => new MockFile(this, name));
    }
  }
  return { File: MockFile, Directory: MockDirectory, Paths: { document: 'file://documents' } };
});

const records = () =>
  [...mockFiles.entries()]
    .filter(([name]) => name.startsWith('diagnostic_js_'))
    .flatMap(([, value]) =>
      value
        .trim()
        .split('\n')
        .filter(Boolean)
        .map((line) => JSON.parse(line))
    );

afterEach(async () => {
  await flushDiagnosticEvents();
  resetDiagnosticWrites();
  mockFiles.clear();
  jest.restoreAllMocks();
});

test('persists state transitions but samples repeated states, without raw payloads', async () => {
  jest.spyOn(Date, 'now').mockReturnValue(Date.parse('2026-12-19T00:00:00Z'));
  recordDiagnostic('provider', 'read', 'ok', { provider: 'root' });
  recordDiagnostic('provider', 'read', 'ok', { provider: 'root' });
  recordDiagnostic('provider', 'read', 'unavailable', { provider: 'root' });
  recordDiagnostic('provider', 'read', 'ok', { provider: 'root' });
  await flushDiagnosticEvents();
  expect(records().map((entry) => entry.outcome)).toEqual(['ok', 'unavailable', 'ok']);
});

test('rotates bounded diagnostics and deletes outdated diagnostic logs only', async () => {
  jest.spyOn(Date, 'now').mockReturnValue(Date.parse('2026-12-20T00:00:00Z'));
  mockFiles.set('diagnostic_js_2026-12-01.txt', 'old');
  mockFiles.set('app_2026-12-01.txt', 'raw');
  mockFiles.set('diagnostic_js_2026-12-20.txt', 'x'.repeat(1024 * 1024));
  recordDiagnostic('remote', 'refresh', 'ok');
  await flushDiagnosticEvents();
  expect(mockFiles.has('diagnostic_js_2026-12-01.txt')).toBe(false);
  expect(mockFiles.get('app_2026-12-01.txt')).toBe('raw');
  expect(records()).toHaveLength(1);
});

test('clearing drops already queued writes and operation errors retain only safe status', async () => {
  recordDiagnostic('runtime', 'start', 'started');
  resetDiagnosticWrites();
  const error = Object.assign(new Error('private server password'), { response: { status: 401 } });
  await expect(
    traceDiagnostic('sync', 'upload', async () => {
      throw error;
    })
  ).rejects.toBe(error);
  await flushDiagnosticEvents();
  expect(records().map((entry) => entry.outcome)).toEqual(['started', 'failed']);
  expect(records()[1].httpStatus).toBe(401);
  expect(JSON.stringify(records())).not.toContain('private server password');
});
