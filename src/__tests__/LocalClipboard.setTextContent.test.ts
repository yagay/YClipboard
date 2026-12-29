import * as Clipboard from 'expo-clipboard';
import * as FileSystem from 'expo-file-system';
import { AppState, Platform } from 'react-native';
import { configService } from '@/services/ConfigService';
import { writePrivilegedText } from '@/services/clipboard/PrivilegedClipboard';
import type { AppConfig } from '@/types/storage';

jest.mock('@/services/ConfigService', () => ({ configService: { getConfig: jest.fn() } }));
jest.mock('@/services/clipboard/PrivilegedClipboard', () => ({ writePrivilegedText: jest.fn() }));

jest.mock('@/utils/clipboardProxy', () => ({
  getStringAsync: jest.fn(),
  hasImageAsync: jest.fn(),
  saveImageToFileAsync: jest.fn(),
}));

jest.mock('@/utils/index', () => ({
  isTextInvalid: (text?: string | null) => !text,
}));

import { localClipboard } from '@/services/clipboard/LocalClipboard';
import type { ClipboardContent } from '@/types/clipboard';

const MockedFile = FileSystem.File as unknown as jest.Mock;

describe('LocalClipboard.setTextContent', () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it('copies full text from fileUri when text content only contains a preview', async () => {
    const fullText = '完整文本'.repeat(500);
    const fileText = jest.fn().mockResolvedValue(fullText);
    MockedFile.mockImplementation((uri: string) => ({
      uri,
      text: fileText,
    }));

    const content: ClipboardContent = {
      type: 'Text',
      text: '完整文本'.repeat(20) + '...',
      fileUri: 'file://documents/full-text.txt',
      fileName: 'full-text.txt',
      fileSize: fullText.length,
      profileHash: 'full-text-hash',
      localClipboardHash: 'full-text-hash',
      hasData: true,
      timestamp: Date.now(),
    };

    await localClipboard.setTextContent(content);

    expect(fileText).toHaveBeenCalledTimes(1);
    expect(Clipboard.setStringAsync).toHaveBeenCalledWith(fullText);
  });

  it('falls back to fetch when File API cannot read the text file', async () => {
    const fullText = 'fallback full text';
    MockedFile.mockImplementation((uri: string) => ({
      uri,
      text: jest.fn().mockRejectedValue(new Error('file api failed')),
    }));
    global.fetch = jest.fn().mockResolvedValue({
      text: jest.fn().mockResolvedValue(fullText),
    }) as jest.Mock;

    const content: ClipboardContent = {
      type: 'Text',
      text: 'fallback...',
      fileUri: 'file://documents/fallback.txt',
      fileName: 'fallback.txt',
      hasData: true,
      profileHash: 'fallback-hash',
    };

    await localClipboard.setTextContent(content);

    expect(global.fetch).toHaveBeenCalledWith(content.fileUri);
    expect(Clipboard.setStringAsync).toHaveBeenCalledWith(fullText);
  });

  it('routes background text writes through the selected Root provider', async () => {
    const originalState = AppState.currentState;
    const originalPlatform = Platform.OS;
    try {
      AppState.currentState = 'background';
      Platform.OS = 'android';
      jest.mocked(configService.getConfig).mockResolvedValue({
        clipboardAccessMode: 'root',
      } as AppConfig);
      jest.mocked(writePrivilegedText).mockResolvedValue('ok');
      await localClipboard.setTextContent({
        type: 'Text',
        text: 'background text',
        hasData: false,
      });
      expect(writePrivilegedText).toHaveBeenCalledWith('root', 'background text');
      expect(Clipboard.setStringAsync).not.toHaveBeenCalled();
    } finally {
      AppState.currentState = originalState;
      Platform.OS = originalPlatform;
    }
  });
});
