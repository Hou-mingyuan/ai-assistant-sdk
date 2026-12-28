import { describe, expect, it } from 'vitest';

import { getMessages } from './i18n';

describe('assistant accessibility labels', () => {
  it('provides a readable scroll-to-bottom label for every supported locale', () => {
    for (const locale of ['en', 'zh', 'ja', 'ko'] as const) {
      const label = getMessages(locale).scrollToBottom;

      expect(label).toBeTruthy();
      expect(label).not.toBe('↓');
    }
  });

  it('provides localized streaming pill labels for scroll-to-bottom across locales', () => {
    expect(getMessages('zh').scrollToBottomStreaming).toBe('正在生成');
    expect(getMessages('en').scrollToBottomStreaming).toBe('Streaming');
    expect(getMessages('ja').scrollToBottomStreaming).toBe('生成中');
    expect(getMessages('ko').scrollToBottomStreaming).toBe('생성 중');
  });
});
