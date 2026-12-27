// A separate host used only by browser tests. No credentials or remote services.
import { reactive } from 'vue'
import { createAssistantLauncher } from '@ai-assistant/vue/launcher'

const options = reactive({
  locale: 'zh' as const,
  scopeKey: 'first',
  knowledge: { collection: 'monthly' },
  persistHistory: false,
  persistPanelState: false,
  persistFabPosition: false,
})
const helper = createAssistantLauncher(options)
const status = document.createElement('output')
status.id = 'result'
document.body.prepend(status)
function action(id: string, perform: () => void) {
  const button = document.createElement('button')
  button.className = 'assistant-loader-fab'
  button.id = id
  button.textContent = id
  button.addEventListener('click', perform)
  document.body.prepend(button)
}

action('login', () => { options.scopeKey = 'second' })
action('change-collection', () => { options.knowledge.collection = 'travel' })
action('ordinary', async () => {
  status.value = await helper.openDraftWithStatus('宿主的新问题')
})
action('offer', async () => {
  status.value = await helper.openKnowledgeDraftWithStatus('旧月报', {
    id: 'east', version: 3, sourceName: '华东', collection: 'monthly',
  })
})
await helper.open()
