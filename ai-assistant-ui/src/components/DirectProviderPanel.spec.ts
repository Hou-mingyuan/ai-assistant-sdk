import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { ref } from 'vue';
import {
  createDefaultConnectionConfig,
  useConnectionConfig,
  type DirectProviderConfig,
} from '../composables/useConnectionConfig';
import DirectProviderPanel from './DirectProviderPanel.vue';

const service: DirectProviderConfig = {
  id: 'fixture',
  protocol: 'openai',
  name: '本地示例',
  baseUrl: 'https://provider.example.invalid/v1',
  apiKey: 'private-fixture',
  activeModel: '',
  models: [],
};
const transport = vi.fn<typeof fetch>();
const views: Array<{ unmount: () => void }> = [];
function panel(via = true, host = '/gateway') {
  const onStatus = vi.fn();
  const wrapper = mount(DirectProviderPanel, {
    props: {
      onStatus,
      providers: [{ ...service }],
      activeProviderId: service.id,
      isZh: true,
      isDark: false,
      proxyViaBackend: via,
      hostBaseUrl: host,
    },
  });
  views.push(wrapper);
  const check = () =>
    wrapper
      .findAll('button')
      .find((button) => button.text().includes('获取模型'))!
      .trigger('click');
  return { wrapper, check, onStatus };
}
beforeEach(() => {
  localStorage.clear();
  transport.mockReset();
  vi.stubGlobal('fetch', transport);
});
afterEach(() => {
  for (const item of views.splice(0)) item.unmount();
  localStorage.clear();
  vi.unstubAllGlobals();
});
describe('provider discovery follows the selected route', () => {
  it('does not call a direct provider if a required relay is missing', async () => {
    transport.mockResolvedValue(Response.json({ data: [{ id: 'do-not-read' }] }));
    const { wrapper, check } = panel(true, '');
    await check();
    await flushPromises();
    expect(transport).not.toHaveBeenCalled();
    expect(JSON.stringify(wrapper.emitted('status'))).toContain('后端');
    expect(wrapper.emitted('update:providers')).toBeUndefined();
  });
  it('keeps an explicit relay selection on an unavailable route', () => {
    const url = ref('/gateway');
    const config = useConnectionConfig(url, ref(''));
    config.saveConnectionConfig({
      ...createDefaultConnectionConfig(),
      mode: 'direct',
      providers: [service],
      activeProviderId: service.id,
      directProxyViaBackend: true,
      backendBaseUrl: '',
    });
    expect(config.isRelayViaBackend.value).toBe(true);
    url.value = '';
    expect(config.effectiveBaseUrl.value).toBe('');
    expect(config.effectiveToken.value).toBe('');
    url.value = '/new';
    expect(config.isRelayViaBackend.value).toBe(true);
  });
  it('never accepts a stale catalog after a gateway change even on the same provider', async () => {
    let finish!: (r: Response) => void;
    transport.mockImplementationOnce(
      () =>
        new Promise((ok) => {
          finish = ok;
        }),
    );
    const { wrapper, check } = panel();
    await check();
    expect(transport.mock.calls[0][0]).toBe('/gateway/models/discover');
    const previous = transport.mock.calls[0][1]?.signal;
    await wrapper.setProps({ hostBaseUrl: '/next' });
    expect(previous?.aborted).toBe(true);
    transport.mockResolvedValueOnce(Response.json({ success: true, models: ['current'] }));
    await check();
    await flushPromises();
    finish(Response.json({ success: true, models: ['stale'] }));
    await flushPromises();
    const updates = JSON.stringify(wrapper.emitted('update:providers'));
    expect(updates).toContain('current');
    expect(updates).not.toContain('stale');
  });
  it('aborts on unmount and never displays a server error that contains a key', async () => {
    let finish!: (r: Response) => void;
    transport.mockImplementationOnce(
      () =>
        new Promise((ok) => {
          finish = ok;
        }),
    );
    const { wrapper, check, onStatus } = panel(false);
    await check();
    const request = transport.mock.calls[0][1];
    expect(request?.redirect).toBe('error');
    views.pop();
    wrapper.unmount();
    expect(request?.signal?.aborted).toBe(true);
    finish(Response.json({ error: { message: service.apiKey } }, { status: 401 }));
    await flushPromises();
    expect(onStatus).toHaveBeenCalledTimes(1);
    expect(onStatus).toHaveBeenCalledWith({ ok: true, text: '' });
  });
  it('makes connection errors actionable without echoing upstream details', async () => {
    transport.mockResolvedValueOnce(
      Response.json({ error: { message: service.apiKey } }, { status: 401 }),
    );
    const { wrapper, check } = panel(false);
    await check();
    await flushPromises();
    const state = JSON.stringify(wrapper.emitted('status'));
    expect(state).not.toContain(service.apiKey);
    expect(state).toContain('检查');
    expect(wrapper.find('.ai-prov-diag.is-err').text()).not.toContain(service.apiKey);
    expect(wrapper.find('.ai-prov-retry-btn').exists()).toBe(true);
  });
  it('shows structured readiness status, masked key indicator, and protocol keyboard navigation', async () => {
    const { wrapper } = panel(true, '/gateway');
    expect(wrapper.find('.ai-prov-diag').text()).toContain('后端转发');
    expect(wrapper.find('.ai-prov-key-pill.is-set').text()).toContain('已填写');
    expect(wrapper.text()).not.toContain(service.apiKey);

    const protoRadios = wrapper.findAll('.ai-prov-proto-btn');
    expect(protoRadios).toHaveLength(4);
    await protoRadios[0]!.trigger('keydown', { key: 'ArrowRight' });
    const updates = wrapper.emitted('update:providers');
    expect(updates).toBeTruthy();
    expect((updates![0]![0] as DirectProviderConfig[])[0]!.protocol).toBe('openai-responses');
  });
});
