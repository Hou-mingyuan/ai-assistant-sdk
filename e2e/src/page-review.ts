import { createAssistantLauncher } from '@ai-assistant/vue/launcher'
import { bindDraftEntry } from './draft-entry'

const amount = document.querySelector<HTMLElement>('#amount')!
const params = new URLSearchParams(location.search)
const launcher = createAssistantLauncher({
  locale: 'zh',
  baseUrl: '/ai-assistant',
  persistFabPosition: false,
  persistPanelState: false,
  persistHistory: false,
  theme: location.hash === '#dark' ? 'dark' : 'light',
  pageContextBlocks: [
    { selector: params.has('missing') ? '#absent' : '#public', label: '申请详情' },
  ],
  smartPageContext: true,
})
const entry = bindDraftEntry({
  open: (signal) => launcher.openDraftWithStatus('请分析当前页面的出差申请，几人同行，住几晚？', signal),
  ready: () => '请先查看“本页资料”。草稿还没有发出。',
  busy: '请先处理当前草稿或附件，再点击提问。',
  invalid: '请检查问题内容和长度，再点击提问。',
})
document.querySelector('#change')!.addEventListener('click', () => {
  amount.textContent = amount.textContent === '2,160.00 元' ? '2,340.00 元' : '2,160.00 元'
  entry.interrupt('金额已变更。发送前请再核对一次。', '金额已变更，已取消打开。请核对金额后再提问。')
})
