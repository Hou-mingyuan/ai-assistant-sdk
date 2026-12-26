import { createAssistantLauncher } from '@ai-assistant/vue/launcher'

const button = document.querySelector<HTMLButtonElement>('#ask')!
const amount = document.querySelector<HTMLElement>('#amount')!
const status = document.querySelector<HTMLElement>('#status')!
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
  onAssistantError: () => {
    status.textContent = '本次没有打开，请稍后重试。'
  },
})
button.addEventListener('click', async () => {
  button.disabled = true
  const accepted = await launcher.openDraft('请分析当前页面的出差申请，几人同行，住几晚？')
  status.textContent = accepted
    ? '请先查看“本页资料”。草稿还没有发出。'
    : '请先处理当前草稿或附件，再点击提问。'
  button.disabled = false
})
document.querySelector('#change')!.addEventListener('click', () => {
  amount.textContent = amount.textContent === '2,160.00 元' ? '2,340.00 元' : '2,160.00 元'
  status.textContent = '金额已变更。发送前请再核对一次。'
})
