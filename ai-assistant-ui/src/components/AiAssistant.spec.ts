import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { __clearApiCachesForTests } from '../utils/api';
import AiAssistant from './AiAssistant.vue';

function createFetchMock() {
  return vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes('/models')) {
      return new Response(
        JSON.stringify({
          models: ['gpt-4o-mini'],
          defaultModel: 'gpt-4o-mini',
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      );
    }
    if (url.includes('/file/summarize')) {
      const form = init?.body as FormData | undefined;
      const question = form?.get('question');
      return new Response(
        JSON.stringify({
          success: true,
          result: question ? `Answer for "${String(question)}"` : 'File summary',
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      );
    }
    return new Response(JSON.stringify({ success: true, status: 'running' }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    });
  });
}

function firePointer(target: EventTarget, type: string, clientX: number, clientY: number) {
  const ev = new Event(type, { bubbles: true, cancelable: true });
  Object.defineProperties(ev, {
    button: { value: 0 },
    pointerId: { value: 1 },
    clientX: { value: clientX },
    clientY: { value: clientY },
  });
  target.dispatchEvent(ev);
}

describe('AiAssistant streamlined widget', () => {
  const fetchSpy = createFetchMock();

  beforeEach(() => {
    localStorage.clear();
    __clearApiCachesForTests();
    fetchSpy.mockClear();
    vi.stubGlobal('fetch', fetchSpy);
    vi.stubGlobal('matchMedia', () => ({
      matches: false,
      media: '',
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }));
    Object.defineProperty(window, 'innerWidth', { value: 1280, configurable: true });
    Object.defineProperty(window, 'innerHeight', { value: 800, configurable: true });
    if (!HTMLElement.prototype.scrollIntoView) {
      HTMLElement.prototype.scrollIntoView = vi.fn();
    }
    if (!HTMLElement.prototype.setPointerCapture) {
      HTMLElement.prototype.setPointerCapture = vi.fn();
    }
    if (!HTMLElement.prototype.releasePointerCapture) {
      HTMLElement.prototype.releasePointerCapture = vi.fn();
    }
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('switches starter instructions without losing or sending the draft, then offers follow-ups only on success', async () => {
    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: { provide: { 'ai-assistant-options': { locale: 'zh', persistHistory: false } } },
    });
    await wrapper.get('.ai-fab').trigger('click', { detail: 0 });
    await flushPromises();
    const input = wrapper.get('textarea.ai-footer-textarea');
    await input.setValue('周五交付，2 人同行');
    const chips = wrapper.findAll('.ai-suggestion');
    expect(chips.map((c) => c.text())).toEqual(['上传文件', '提炼要点', '润色文字', '翻译']);
    await chips[1]!.trigger('click');
    await chips[2]!.trigger('click');
    await chips[2]!.trigger('click');
    expect((input.element as HTMLTextAreaElement).value).toBe(
      '请润色以下文字，保留原意，让表达更自然。\n周五交付，2 人同行',
    );
    expect(document.activeElement).toBe(input.element);
    expect(wrapper.vm.messages).toHaveLength(0);
    wrapper.vm.messages.push({ role: 'user', content: '你好' });
    await flushPromises();
    expect(wrapper.find('.ai-prompts').exists()).toBe(false);
    wrapper.vm.messages.push({ role: 'assistant', content: '你好，请问有什么需要？' });
    await flushPromises();
    expect(wrapper.get('.ai-context-trigger').text()).toContain('引用最近 1 轮');
    expect((input.element as HTMLTextAreaElement).value).toContain('周五交付，2 人同行');
    await input.setValue('');
    expect(wrapper.findAll('.ai-suggestion').map((c) => c.text())).toEqual([
      '更简洁',
      '整理成表格',
      '列出下一步',
    ]);
    wrapper.unmount();
  });

  it('gives the host starter prompts priority', async () => {
    const wrapper = mount(AiAssistant, {
      global: {
        provide: {
          'ai-assistant-options': { quickPrompts: [{ label: '查政策', text: '报销政策有哪些？' }] },
        },
      },
    });
    await wrapper.get('.ai-fab').trigger('click');
    await flushPromises();
    expect(wrapper.find('.ai-prompts').exists()).toBe(false);
    await wrapper.get('.ai-empty-starter').trigger('click');
    expect((wrapper.get('.ai-footer-textarea').element as HTMLTextAreaElement).value).toBe(
      '报销政策有哪些？',
    );
    wrapper.unmount();
  });

  it('opens streamlined panel with 6 edge-dock style settings and collapses on outside mousedown', async () => {
    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: {
        provide: {
          'ai-assistant-options': {
            baseUrl: '/ai-assistant',
            locale: 'zh',
            formAutoFill: true,
          },
        },
      },
    });

    firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 20, 20);
    firePointer(window, 'pointerup', 20, 20);
    await flushPromises();

    expect(wrapper.find('.ai-panel').exists()).toBe(true);
    expect(wrapper.find('.ai-header-settings').exists()).toBe(true);
    expect(wrapper.findAll('.ai-empty-starter')).toHaveLength(0);

    await wrapper.find('.ai-header-settings').trigger('click');
    await flushPromises();

    const tabs = wrapper.findAll('.ai-settings-tab');
    expect(tabs).toHaveLength(1);
    await tabs[0].trigger('click');
    await flushPromises();

    const styleCards = wrapper.findAll('.ai-dock-style-card');
    expect(styleCards).toHaveLength(6);
    expect(wrapper.findAll('.ai-dock-quick-btn')).toHaveLength(0);

    await styleCards[3].trigger('click');
    await flushPromises();
    expect(wrapper.find('.ai-assistant-wrapper').classes()).toContain('dock-style-eye-strip');

    // Close settings & collapse panel, then drag orb to right edge to trigger docking
    const outside = document.createElement('div');
    document.body.appendChild(outside);
    outside.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();
    expect(wrapper.find('.ai-panel').exists()).toBe(false);

    firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 600, 300);
    firePointer(window, 'pointermove', 1270, 300);
    firePointer(window, 'pointerup', 1270, 300);
    await flushPromises();
    expect(wrapper.find('.ai-assistant-wrapper').classes()).toContain('edge-dock-right');
    expect(wrapper.find('.ai-assistant-wrapper').classes()).toContain('dock-style-eye-strip');

    // Click docked orb to peek, click again to open panel, then collapse cleanly on outside mousedown
    firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 1270, 300);
    firePointer(window, 'pointerup', 1270, 300);
    await flushPromises();
    firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 1270, 300);
    firePointer(window, 'pointerup', 1270, 300);
    await flushPromises();
    expect(wrapper.find('.ai-panel').exists()).toBe(true);

    outside.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    await flushPromises();

    expect(wrapper.find('.ai-panel').exists()).toBe(false);

    outside.remove();
    wrapper.unmount();
  });

  it.each([
    'txt',
    'md',
    'markdown',
    'csv',
    'tsv',
    'log',
    'json',
    'xml',
    'html',
    'htm',
    'yml',
    'yaml',
    'pdf',
    'docx',
    'doc',
    'xlsx',
    'xls',
  ])('selects and uploads .%s with a question to /file/summarize', async (extension) => {
    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: {
        provide: {
          'ai-assistant-options': {
            baseUrl: '/ai-assistant',
            locale: 'en',
          },
        },
      },
    });

    firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 10, 10);
    firePointer(window, 'pointerup', 10, 10);
    await flushPromises();

    const doc = new File(['hello contract'], `contract.${extension}`, {
      type: 'application/octet-stream',
    });
    const fileInput = wrapper.find('.ai-footer input[type="file"]');
    expect(fileInput.attributes('accept')?.split(',')).toContain(`.${extension}`);
    expect(fileInput.attributes('accept')?.split(',')).toContain('image/*');
    Object.defineProperty(fileInput.element, 'files', { value: [doc], configurable: true });
    await fileInput.trigger('change');
    await flushPromises();

    expect(wrapper.find('.ai-pending-file').text()).toContain(doc.name);

    await wrapper.find('textarea.ai-footer-textarea').setValue('What is the termination clause?');
    await wrapper.find('.ai-send').trigger('click');
    await flushPromises();

    const summarizeCall = fetchSpy.mock.calls.find(([u]) => String(u).includes('/file/summarize'));
    expect(summarizeCall).toBeTruthy();
    const sentForm = summarizeCall![1]?.body as FormData;
    expect(sentForm.get('question')).toBe('What is the termination clause?');
    expect((sentForm.get('file') as File).name).toBe(doc.name);

    expect(wrapper.find('.ai-panel').text()).toContain('What is the termination clause?');
    expect(wrapper.find('.ai-panel').text()).toContain(
      'Answer for "What is the termination clause?"',
    );
    expect(wrapper.find('.ai-pending-file').exists()).toBe(false);

    wrapper.unmount();
  });

  it('configures direct OpenAI-compatible model/API key and streams chat & text-file Q&A', async () => {
    localStorage.clear();
    const encoder = new TextEncoder();
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url === 'https://api.deepseek.com/v1/models') {
        return new Response(
          JSON.stringify({ data: [{ id: 'deepseek-chat' }, { id: 'deepseek-reasoner' }] }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (url === 'https://api.deepseek.com/v1/chat/completions') {
        const body = JSON.parse(String(init?.body || '{}')) as {
          model?: string;
          messages?: Array<{ role: string; content: string }>;
        };
        const lastUser = body.messages?.[body.messages.length - 1]?.content || '';
        const reply = lastUser.includes('notes.txt') ? 'TXT总结完成' : '直连回复成功';
        const stream = new ReadableStream({
          start(controller) {
            controller.enqueue(
              encoder.encode(
                `data: ${JSON.stringify({ choices: [{ delta: { content: reply } }] })}\n\n`,
              ),
            );
            controller.enqueue(encoder.encode('data: [DONE]\n\n'));
            controller.close();
          },
        });
        return new Response(stream, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
        });
      }
      if (url.includes('/models')) {
        return new Response(JSON.stringify({ success: true, models: ['server-model'] }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      return new Response(JSON.stringify({}), { status: 200 });
    });
    vi.stubGlobal('fetch', fetchSpy);

    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: {
        provide: {
          'ai-assistant-options': {
            baseUrl: '/ai-assistant',
            locale: 'zh',
          },
        },
      },
    });

    try {
      firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 20, 20);
      firePointer(window, 'pointerup', 20, 20);
      await flushPromises();

      await wrapper.find('.ai-header-settings').trigger('click');
      await flushPromises();

      expect(wrapper.findAll('.ai-settings-tab')).toHaveLength(1);
      await wrapper.find('.ai-settings-more').trigger('click');
      await wrapper.find('.ai-settings-model-config').trigger('click');
      expect(wrapper.findAll('.ai-conn-mode-btn')).toHaveLength(0);

      expect(wrapper.findAll('.ai-prov-item')).toHaveLength(1);
      await wrapper.find('.ai-prov-add-btn').trigger('click');

      const deepseekPreset = wrapper
        .findAll('.ai-conn-preset-pill')
        .find((el) => el.text().includes('DeepSeek'));
      expect(deepseekPreset).toBeTruthy();
      await deepseekPreset!.trigger('click');

      expect(wrapper.findAll('.ai-prov-item')).toHaveLength(2);

      await wrapper.find('.ai-prov-relay-toggle input[type="checkbox"]').setValue(false);
      await wrapper.find('.ai-conn-secret-wrap input.ai-conn-input').setValue('sk-direct-test');
      await wrapper.find('.ai-conn-mini-btn').trigger('click');
      await flushPromises();

      expect(wrapper.find('.ai-conn-status').text()).toContain('2 个模型');
      expect(wrapper.findAll('.ai-conn-chip')).toHaveLength(2);

      await wrapper.find('input.ai-prov-model-input').setValue('deepseek-coder');
      await wrapper.find('.ai-prov-add-model-btn').trigger('click');
      expect(wrapper.findAll('.ai-conn-chip')).toHaveLength(3);

      const reasonerChip = wrapper
        .findAll('.ai-conn-chip')
        .find((el) => el.text().trim() === 'deepseek-reasoner');
      expect((reasonerChip!.get('input').element as HTMLInputElement).checked).toBe(false);
      await reasonerChip!.get('input').setValue(true);

      await wrapper.find('.ai-conn-btn-primary').trigger('click');
      await flushPromises();
      await wrapper.find('.ai-settings-close').trigger('click');
      await flushPromises();

      const saved = JSON.parse(
        localStorage.getItem('ai-assistant-connection-config-v1') || '{}',
      ) as {
        mode?: string;
        activeProviderId?: string;
        providers?: Array<{ id: string; models: string[]; apiKey: string }>;
        directBaseUrl?: string;
        directModel?: string;
        directApiKey?: string;
      };
      expect(saved.mode).toBe('direct');
      expect(saved.activeProviderId).toBe('deepseek');
      expect(saved.providers).toHaveLength(2);
      expect(saved.providers![1].models).toEqual([
        'deepseek-coder',
        'deepseek-chat',
        'deepseek-reasoner',
      ]);
      expect(saved.directBaseUrl).toBe('https://api.deepseek.com/v1');
      expect(saved.directModel).toBe('deepseek-chat');
      expect(saved.directApiKey).toBe('sk-direct-test');
      expect(wrapper.find('.ai-composer-model-name').text()).toBe('deepseek-chat');
      expect(wrapper.find('.ai-header .ai-composer-model-trigger').exists()).toBe(false);
      await wrapper.find('.ai-composer-model-trigger').trigger('click');
      await wrapper.find('.ai-composer-model-option').trigger('keydown', { key: 'Escape' });
      expect(wrapper.find('.ai-composer-model-menu').exists()).toBe(false);
      expect(wrapper.find('.ai-panel').exists()).toBe(true);
      await wrapper.find('.ai-composer-model-trigger').trigger('click');
      await wrapper.findAll('.ai-composer-model-option')[2]!.trigger('click');
      await flushPromises();
      expect(wrapper.find('.ai-composer-model-name').text()).toBe('deepseek-reasoner');
      expect(
        JSON.parse(localStorage.getItem('ai-assistant-connection-config-v1') || '{}').directModel,
      ).toBe('deepseek-reasoner');

      await wrapper.find('textarea.ai-footer-textarea').setValue('你好，测试直连');
      await wrapper.find('.ai-send').trigger('click');
      await flushPromises();

      const directChatCall = fetchSpy.mock.calls.find(
        ([u]) => String(u) === 'https://api.deepseek.com/v1/chat/completions',
      );
      expect(directChatCall).toBeTruthy();
      expect(JSON.parse(String(directChatCall![1]?.body)).model).toBe('deepseek-reasoner');
      expect((directChatCall![1]?.headers as Record<string, string>).Authorization).toBe(
        'Bearer sk-direct-test',
      );
      expect(wrapper.find('.ai-panel').text()).toContain('直连回复成功');

      const txtFile = new File(['第一行关键内容\n第二行待办'], 'notes.txt', {
        type: 'text/plain',
      });
      const fileInput = wrapper.find('input[type="file"]');
      Object.defineProperty(fileInput.element, 'files', { value: [txtFile], configurable: true });
      await fileInput.trigger('change');
      await wrapper.find('textarea.ai-footer-textarea').setValue('总结重点');
      await wrapper.find('.ai-send').trigger('click');
      await flushPromises();

      expect(fetchSpy.mock.calls.some(([u]) => String(u).includes('/file/summarize'))).toBe(false);
      expect(wrapper.find('.ai-panel').text()).toContain('TXT总结完成');
    } finally {
      wrapper.unmount();
      localStorage.clear();
    }
  });

  it('uses the configured client model for chat and PDF upload without a backend model or feature switch', async () => {
    localStorage.clear();
    const encoder = new TextEncoder();
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url === '/ai-assistant/models') {
        return new Response(
          JSON.stringify({
            success: true,
            models: [],
            defaultModel: '',
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (url === '/ai-assistant/models/discover') {
        return new Response(
          JSON.stringify({
            success: true,
            protocol: 'openai',
            models: ['gpt-5.4-mini', 'gpt-5.4'],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (url === '/ai-assistant/stream') {
        const headers = new Headers(init?.headers);
        expect(headers.get('X-AI-Upstream-Key')).toBe('sk-byok-relay');
        expect(headers.get('X-AI-Upstream-Model')).toBe('gpt-5.4-mini');
        expect(headers.get('X-AI-Upstream-Reasoning-Effort')).toBe('high');
        const stream = new ReadableStream({
          start(controller) {
            controller.enqueue(encoder.encode('data: 代理转发成功\n\n'));
            controller.close();
          },
        });
        return new Response(stream, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
        });
      }
      if (url === '/ai-assistant/file/summarize') {
        const headers = new Headers(init?.headers);
        expect(headers.get('X-AI-Upstream-Base-Url')).toBe('https://api.openai.com/v1');
        expect(headers.get('X-AI-Upstream-Key')).toBe('sk-byok-relay');
        expect(headers.get('X-AI-Upstream-Reasoning-Effort')).toBe('high');
        return new Response(JSON.stringify({ success: true, result: 'PDF 合同条款摘要完成' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      return new Response(JSON.stringify({}), { status: 200 });
    });
    vi.stubGlobal('fetch', fetchSpy);

    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: {
        provide: {
          'ai-assistant-options': {
            baseUrl: '/ai-assistant',
            locale: 'zh',
          },
        },
      },
    });

    try {
      firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 20, 20);
      firePointer(window, 'pointerup', 20, 20);
      await flushPromises();

      await wrapper.find('.ai-header-settings').trigger('click');
      await flushPromises();

      await wrapper.find('.ai-settings-more').trigger('click');
      await wrapper.find('.ai-settings-model-config').trigger('click');

      // No server model is configured; relay is available without a capability flag.
      const relayCheckbox = wrapper.find('.ai-prov-relay-toggle input[type="checkbox"]');
      expect(relayCheckbox.exists()).toBe(true);
      expect((relayCheckbox.element as HTMLInputElement).checked).toBe(true);

      await wrapper.find('.ai-conn-secret-wrap input.ai-conn-input').setValue('sk-byok-relay');
      await wrapper.find('.ai-conn-mini-btn').trigger('click');
      await flushPromises();
      expect(wrapper.find('.ai-conn-status').text()).toContain('后端代理');

      const gpt54MiniChip = wrapper
        .findAll('.ai-conn-chip')
        .find((el) => el.text().trim() === 'gpt-5.4-mini');
      expect(gpt54MiniChip).toBeTruthy();
      await gpt54MiniChip!.get('input').setValue(true);
      await wrapper.get('button[aria-label="移除 gpt-4o-mini"]').trigger('click');
      expect(wrapper.get('.ai-prov-selection-name').text()).toBe('gpt-5.4-mini');
      expect(wrapper.get('.ai-prov-active-tag').text()).toContain('1');

      await wrapper.find('.ai-conn-btn-primary').trigger('click');
      await flushPromises();
      await wrapper.find('.ai-settings-close').trigger('click');
      await flushPromises();

      await wrapper.get('.ai-effort-trigger').trigger('click');
      await wrapper.get('input[type="range"]').setValue('3');
      await wrapper.get('input[type="range"]').trigger('keydown', { key: 'Escape' });
      await wrapper.find('textarea.ai-footer-textarea').setValue('你好，经由后端转发');
      await wrapper.find('.ai-send').trigger('click');
      await flushPromises();

      expect(fetchSpy.mock.calls.some(([u]) => String(u) === '/ai-assistant/stream')).toBe(true);
      expect(fetchSpy.mock.calls.some(([u]) => String(u).includes('api.openai.com'))).toBe(false);
      expect(wrapper.find('.ai-panel').text()).toContain('代理转发成功');

      const pdfFile = new File(['%PDF-1.4 mock binary'], 'contract.pdf', {
        type: 'application/pdf',
      });
      const fileInput = wrapper.find('input[type="file"]');
      Object.defineProperty(fileInput.element, 'files', { value: [pdfFile], configurable: true });
      await fileInput.trigger('change');
      await wrapper.find('textarea.ai-footer-textarea').setValue('总结合同风险');
      await wrapper.find('.ai-send').trigger('click');
      await flushPromises();

      expect(fetchSpy.mock.calls.some(([u]) => String(u) === '/ai-assistant/file/summarize')).toBe(
        true,
      );
      expect(wrapper.find('.ai-panel').text()).toContain('PDF 合同条款摘要完成');
    } finally {
      wrapper.unmount();
      localStorage.clear();
    }
  });

  it('allows switching color theme inside AssistantSettings appearance tab and updates wrapper CSS vars', async () => {
    localStorage.clear();
    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: {
        provide: {
          'ai-assistant-options': {
            baseUrl: '/ai-assistant',
            locale: 'zh',
          },
        },
      },
    });

    try {
      firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 20, 20);
      firePointer(window, 'pointerup', 20, 20);
      await flushPromises();

      await wrapper.find('.ai-header-settings').trigger('click');
      await flushPromises();

      const tabs = wrapper.findAll('.ai-settings-tab');
      expect(tabs).toHaveLength(1);
      expect(tabs[0].text()).toBe('外观与隐藏');
      await tabs[0].trigger('click');
      await flushPromises();

      expect(wrapper.find('.ai-theme-card').exists()).toBe(true);
      const emberSwatch = wrapper.find('.ai-theme-swatch[title="Ember"]');
      expect(emberSwatch.exists()).toBe(true);
      await emberSwatch.trigger('click');
      await flushPromises();

      expect(localStorage.getItem('ai-assistant.theme.palette.v1')).toBe('sunset');
      const wrapperStyle = wrapper.find('.ai-assistant-wrapper').attributes('style') || '';
      expect(wrapperStyle).toContain('--ai-theme-via: #c2410c');

      await wrapper.find('textarea.ai-footer-textarea').setValue('测试主题联动');
      await flushPromises();
      const sendStyle = wrapper.find('.ai-send').attributes('style') || '';
      expect(sendStyle.toLowerCase()).toContain('rgb(194, 65, 12)');
    } finally {
      wrapper.unmount();
      localStorage.clear();
    }
  });

  it('gives clear toast feedback when form fill has no pairs and supports /fill inline or via slash command', async () => {
    localStorage.clear();
    const form = document.createElement('form');
    form.setAttribute('data-ai-fillable', '');
    form.innerHTML = '<input name="customer_name" /><input name="phone" />';
    document.body.appendChild(form);

    const prevClipboardDesc = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
    const readTextSpy = vi.fn().mockResolvedValue('客户姓名: 王五\n电话: 13900001111');
    Object.defineProperty(navigator, 'clipboard', {
      value: { readText: readTextSpy },
      configurable: true,
    });

    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: {
        provide: {
          'ai-assistant-options': {
            baseUrl: '/ai-assistant',
            locale: 'zh',
            formAutoFill: true,
          },
        },
      },
    });

    try {
      firePointer(wrapper.find('.ai-fab').element, 'pointerdown', 20, 20);
      firePointer(window, 'pointerup', 20, 20);
      await flushPromises();

      // 1) Non-KV input clicked with form-fill trigger shows status toast instead of failing silently
      await wrapper.find('textarea.ai-footer-textarea').setValue('普通聊天文字');
      await wrapper.find('.ai-tools-trigger').trigger('click');
      await wrapper.find('.ai-form-fill-trigger').trigger('click');
      await flushPromises();
      expect(wrapper.find('.ai-status-toast').text()).toContain('未识别到');

      // 2) Typing `/fill customer_name: 李四` + Send opens FormAutoFillDialog directly
      await wrapper.find('textarea.ai-footer-textarea').setValue('/fill customer_name: 李四');
      await wrapper.find('.ai-send').trigger('click');
      await flushPromises();
      expect(document.querySelector('.ai-form-fill-dialog')).toBeTruthy();
      expect(document.body.textContent).toContain('李四');
      (document.querySelector('.ai-form-fill-btn-secondary') as HTMLButtonElement | null)?.click();
      await flushPromises();

      // 3) Selecting `/fill` from slash menu clears `/fill` and reads clipboard
      await wrapper.find('textarea.ai-footer-textarea').setValue('/fill');
      await flushPromises();
      const fillItem = wrapper.findAll('.ai-slash-item').find((el) => el.text().includes('/fill'));
      expect(fillItem).toBeTruthy();
      await fillItem!.trigger('click');
      await flushPromises();
      expect(readTextSpy).toHaveBeenCalled();
      expect(document.querySelector('.ai-form-fill-dialog')).toBeTruthy();
      expect(document.body.textContent).toContain('王五');
    } finally {
      wrapper.unmount();
      form.remove();
      if (prevClipboardDesc) {
        Object.defineProperty(navigator, 'clipboard', prevClipboardDesc);
      }
      localStorage.clear();
    }
  });
});
