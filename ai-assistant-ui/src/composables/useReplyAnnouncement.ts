import { nextTick, ref } from 'vue';

/** Keep queued screen-reader text within the session/identity that produced it. */
export function useReplyAnnouncement() {
  const text = ref('');
  const generation = ref(0);

  function reset() {
    generation.value++;
    text.value = '';
  }

  function queue(content: string, scope: number, isCurrent: () => boolean) {
    if (scope !== generation.value) return;
    text.value = '';
    void nextTick(() => {
      if (scope === generation.value && isCurrent()) text.value = content.slice(0, 1000);
    });
  }

  return { text, scope: () => generation.value, reset, queue };
}
