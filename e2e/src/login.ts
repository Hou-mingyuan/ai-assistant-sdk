import { createApp, h, reactive, ref } from 'vue'
import Assistant, {
  AiAssistant,
  useAiAssistant,
  type AiAssistantOptions,
} from '@ai-assistant/vue/core'
import '@ai-assistant/vue/dist/style.css'

// A reactive login, including hosts that authenticate with cookies alone.
const cookie = location.search === '?cookie'
const manual = location.search === '?manual'
const config = reactive<AiAssistantOptions>({
  autoMountToBody: !manual,
  baseUrl: '/ai-assistant',
  persistHistory: true,
  scopeKey: 'first-login',
  ...(cookie ? {} : { tenantId: 'north', accessToken: 'synthetic-north' }),
  formAutoFill: { target: '#expense' },
})
function switchLogin() {
  if (!cookie) {
    config.accessToken = 'synthetic-south'
    config.tenantId = 'south'
  }
  config.scopeKey = 'second-login'
}

createApp({
  setup() {
    const sdk = useAiAssistant()
    const widget = ref<{ isOpen: boolean }>()
    return () =>
      h('main', [
        manual && h(AiAssistant, { ref: widget }),
        manual &&
          h(
            'button',
            {
              id: 'open',
              onClick: () => {
                if (widget.value) widget.value.isOpen = true
              },
            },
            'Ask about this page',
          ),
        h('button', { id: 'change-login', onClick: switchLogin }, 'Change login'),
        h(
          'button',
          { id: 'file', onClick: () => sdk.upload(new File(['fixture'], 'file.txt')) },
          'Upload',
        ),
        h('button', { id: 'ask', onClick: () => sdk.chat('new question') }, 'Ask'),
        h('button', { id: 'cancel', onClick: sdk.cancel }, 'Cancel request'),
        h('output', { id: 'status' }, sdk.loading.value ? 'pending' : 'ready'),
        h('output', { id: 'reply' }, sdk.error.value || sdk.result.value),
      ])
  },
})
  .use(Assistant, config)
  .mount('#app')
