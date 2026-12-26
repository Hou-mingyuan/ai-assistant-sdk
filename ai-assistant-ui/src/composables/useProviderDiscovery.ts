import { computed, onScopeDispose, shallowRef, watch, type Ref } from 'vue';
import { discoverUpstreamModels } from '../utils/api';
import { fetchProviderModels } from '../utils/directOpenAi';
import type { DirectProviderConfig } from './useConnectionConfig';

export function useProviderDiscovery(
  current: Readonly<Ref<DirectProviderConfig | undefined>>,
  relay: Readonly<Ref<boolean>>,
  gateway: Readonly<Ref<string>>,
  token: Readonly<Ref<string>>,
  zh: () => boolean,
  apply: (settings: Partial<DirectProviderConfig>) => void,
  status: (ok: boolean, text: string) => void,
) {
  const active = shallowRef<AbortController | null>(null);
  function cancel() {
    const request = active.value;
    active.value = null;
    request?.abort();
  }
  watch(
    [
      () => current.value?.id,
      () => current.value?.protocol,
      () => current.value?.apiKey,
      () => current.value?.baseUrl,
      relay,
      gateway,
      token,
    ],
    cancel,
    { flush: 'sync' },
  );
  onScopeDispose(cancel);

  function failed() {
    // Error bodies can contain credentials or a private gateway address.
    status(
      false,
      zh()
        ? '没有获取到模型。请检查地址、访问权限和网络后重试。'
        : 'Could not load models. Check the address, access and network, then retry.',
    );
  }

  async function fetchModelsForCurrent() {
    const selected = current.value;
    if (!selected || !selected.baseUrl.trim() || active.value) return;
    if (relay.value && !gateway.value) {
      status(
        false,
        zh()
          ? '请先填写后端地址，或明确选择浏览器直连。'
          : 'Enter a backend address or explicitly choose a direct browser connection.',
      );
      return;
    }
    const request = new AbortController();
    active.value = request;
    const { baseUrl, protocol, apiKey } = selected;
    const useRelay = relay.value;
    status(true, '');
    try {
      if (active.value !== request) return;
      const result = useRelay
        ? await discoverUpstreamModels(
            gateway.value,
            { baseUrl, protocol, apiKey },
            token.value || undefined,
            undefined,
            request.signal,
          )
        : await fetchProviderModels(protocol, baseUrl, apiKey, request.signal);
      if (active.value !== request || !current.value) return;
      if (!result.success) return failed();
      const provider = current.value;
      const availableModels = Array.from(
        new Set([...result.models, ...provider.models].filter(Boolean)),
      );
      const models = provider.models.length ? provider.models : availableModels.slice(0, 1);
      apply({ availableModels, models, activeModel: provider.activeModel || models[0] || '' });
      if (active.value === request)
        status(
          true,
          zh()
            ? '连接成功，获取到 ' +
                result.models.length +
                ' 个模型' +
                (useRelay ? '（后端转发）' : '')
            : 'Connected (' +
                result.models.length +
                ' models' +
                (useRelay ? ' via backend relay' : '') +
                ')',
        );
    } catch {
      if (active.value === request) failed();
    } finally {
      if (active.value === request) active.value = null;
    }
  }
  return { fetchModelsForCurrent, fetchingModels: computed(() => !!active.value) };
}
