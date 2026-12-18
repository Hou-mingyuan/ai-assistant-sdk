import { nextTick } from 'vue';
import { describe, expect, it } from 'vitest';
import { useReplyAnnouncement } from './useReplyAnnouncement';

describe('reply announcements', () => {
  it('announces a normal current response after the DOM update', async () => {
    const live = useReplyAnnouncement();
    live.queue('普通回答', live.scope(), () => true);
    await nextTick();
    expect(live.text.value).toBe('普通回答');
  });

  it('clears old text and invalidates queued and later stale completions on reset', async () => {
    const live = useReplyAnnouncement();
    const oldScope = live.scope();
    live.queue('已读报', oldScope, () => true);
    await nextTick();
    live.queue('SYNTHETIC_OLD_PENDING', oldScope, () => true);
    live.reset();
    expect(live.text.value).toBe('');
    live.queue('SYNTHETIC_OLD_LATE_REPLY', oldScope, () => true);
    await nextTick();
    expect(live.text.value).toBe('');
    live.queue('新会话的正常回答', live.scope(), () => true);
    await nextTick();
    expect(live.text.value).toBe('新会话的正常回答');
  });

  it('does not queue content from a row no longer in the current view', async () => {
    const live = useReplyAnnouncement();
    live.queue('取代之前的旧内容', live.scope(), () => false);
    await nextTick();
    expect(live.text.value).toBe('');
  });
});
