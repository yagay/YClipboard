import { createDiagnosticRecord, isDiagnosticLogName } from '@/utils/DiagnosticEvents';

describe('structured diagnostics privacy', () => {
  it('drops clipboard text, credentials, paths, unrecognized enums and arbitrary fields', () => {
    const record = createDiagnosticRecord(
      'provider',
      'read',
      'ok',
      {
        provider: 'root',
        type: 'secret-password',
        elapsedMs: 12.4,
        count: Infinity,
        enabled: true,
        token: 'secret-token',
        text: 'private clipboard',
        filePath: '/private/file',
      } as Parameters<typeof createDiagnosticRecord>[3],
      0
    );
    expect(record).toEqual({
      timestamp: '1970-01-01T00:00:00.000Z',
      source: 'js',
      component: 'provider',
      action: 'read',
      outcome: 'ok',
      provider: 'root',
      elapsedMs: 12,
      enabled: true,
    });
  });
  it('exports native Gboard stage metrics without exposing clipboard contents', () => {
    const result = createDiagnosticRecord('gboard', 'probe', 'ok', {
      nativeDiscovered: true,
      nativeRegistered: true,
      nativeLoads: 1,
      nativeConverted: 3,
      nativeInjected: 2,
      providerQueries: 4,
      accepted: 5,
    });
    expect(result).toMatchObject({
      nativeDiscovered: true,
      nativeRegistered: true,
      nativeLoads: 1,
      nativeConverted: 3,
      nativeInjected: 2,
      providerQueries: 4,
      accepted: 5,
    });
  });
  it('exports comma emoji hook state and counts without payloads', () => {
    const result = createDiagnosticRecord('gboard', 'probe', 'ok', {
      hideCommaEmoji: true,
      commaEmojiDiscovered: true,
      commaEmojiRegistered: 2,
      commaEmojiFiltered: 3,
      commaEmojiRejected: 0,
      commaEmojiDynamic: true,
    });
    expect(result).toMatchObject({
      hideCommaEmoji: true,
      commaEmojiDiscovered: true,
      commaEmojiRegistered: 2,
      commaEmojiFiltered: 3,
      commaEmojiRejected: 0,
      commaEmojiDynamic: true,
    });
  });
  it('exports spacebar recognition and native subtype confirmation separately', () => {
    const result = createDiagnosticRecord('gboard', 'probe', 'ok', {
      spaceSwipe: true,
      spaceSwipeRegistered: 1,
      spaceSwipeCandidates: 8,
      spaceSwipeSwitched: 3,
      spaceSwipeConfirmed: 2,
      spaceSwipeNative: 4,
      spaceSwipeRejected: 1,
      spaceSwipeSameLanguage: 1,
      spaceSwipeDynamic: true,
    });
    expect(result).toMatchObject({
      spaceSwipe: true,
      spaceSwipeRegistered: 1,
      spaceSwipeCandidates: 8,
      spaceSwipeSwitched: 3,
      spaceSwipeConfirmed: 2,
      spaceSwipeNative: 4,
      spaceSwipeRejected: 1,
      spaceSwipeSameLanguage: 1,
      spaceSwipeDynamic: true,
    });
  });
  it('keeps symbol swipe model binding separate from native dispatch', () => {
    const result = createDiagnosticRecord('gboard', 'probe', 'ok', {
      symbolSwipe: true,
      symbolSwipeRegistered: 3,
      symbolSwipeDynamic: true,
      symbolSwipeCandidates: 26,
      symbolSwipeBound: 10,
      symbolSwipeDispatched: 2,
      symbolSwipeGated: 3,
      symbolSwipeRejected: 1,
    });
    expect(result).toMatchObject({
      symbolSwipe: true,
      symbolSwipeRegistered: 3,
      symbolSwipeDynamic: true,
      symbolSwipeCandidates: 26,
      symbolSwipeBound: 10,
      symbolSwipeDispatched: 2,
      symbolSwipeGated: 3,
      symbolSwipeRejected: 1,
    });
  });
  it('ignores retired Gboard metrics while preserving gesture and clipboard diagnostics', () => {
    const legacyProbe = {
      mixedInput: true,
      mixedInputHandled: 4,
      symbolSwipeDirect: 2,
      spaceSwipeConfirmed: 1,
      nativeInjected: 3,
    };
    const result = createDiagnosticRecord('gboard', 'probe', 'ok', legacyProbe);
    expect(result).not.toHaveProperty('mixedInput');
    expect(result).not.toHaveProperty('mixedInputHandled');
    expect(result).toMatchObject({
      symbolSwipeDirect: 2,
      spaceSwipeConfirmed: 1,
      nativeInjected: 3,
    });
  });
  it('only exports structured diagnostic logs, not raw logs', () => {
    expect(isDiagnosticLogName('diagnostic_js_2026-12-19.txt')).toBe(true);
    expect(isDiagnosticLogName('diagnostic_native_2026-12-19.txt')).toBe(true);
    expect(isDiagnosticLogName('app_2026-12-19.txt')).toBe(false);
    expect(isDiagnosticLogName('kotlin_2026-12-19.txt')).toBe(false);
  });
});
