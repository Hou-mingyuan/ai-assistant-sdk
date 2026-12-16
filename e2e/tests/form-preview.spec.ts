import { test, expect, type Page } from '@playwright/test'

async function fields(page:Page){
  return page.locator('#expense input').evaluateAll(nodes=>nodes.map(node=>(node as HTMLInputElement).value))
}

test.describe('review typed form fields',()=>{
  const draft = "/fill 出差地点: 上海\n出发日期: 2025-02-30\n同行人数: 2人3晚\n预算金额: ￥1,280.50"
  const initial=['','2025-02-18','4','']
  test.beforeEach(async({page})=>{
    await page.goto('/?form-review')
    await page.evaluate(()=>{
      document.querySelector('#app')!.insertAdjacentHTML('afterend','<form id="expense" data-ai-fillable><h2>出差申请</h2><label>出差地点<input name="city" value=""/></label><label>出发日期<input name="day" type="date" value="2025-02-18" /></label><label>同行人数<input name="people" type="number" min="1" max="20" value="4"/></label><label>预算金额<input name="amount" type="number" min="0" step="0.01"/></label></form>')
    })
    await page.locator('.ai-fab').press('Enter')
    await page.locator('.ai-footer-textarea').fill(draft)
    await page.locator('.ai-footer-textarea').press('Enter')
    await expect(page.locator('.ai-form-fill-dialog')).toBeVisible()
  })
  for(const width of [1280,360]){
    test('edits, confirms, and undoes only unchanged fields at width '+width,async({page})=>{
      await page.setViewportSize({width,height:810})
      const panel=page.locator('.ai-form-fill-dialog')
      const rows=panel.locator('tbody tr')
      await expect(rows).toHaveCount(4)
      await expect(panel.locator('.ai-form-fill-editor[aria-invalid=true]')).toHaveCount(2)
      await expect(rows.nth(1).getByRole('checkbox')).toBeDisabled()
      await expect(rows.nth(2).getByRole('checkbox')).toBeDisabled()
      await expect(panel.locator('.ai-form-fill-btn-primary')).toContainText('2')
      expect(await fields(page)).toEqual(initial)
      const frame=panel.locator('.ai-form-fill-table-wrapper')
      expect(await frame.evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1)
      await rows.nth(1).getByRole('textbox').fill('2025年2月28日')
      await rows.nth(2).getByRole('textbox').fill('2人')
      await expect(rows.nth(1)).toContainText('2025-02-28')
      await expect(rows.nth(3)).toContainText('1280.50')
      await expect(rows.nth(2).getByRole('checkbox')).not.toBeChecked()
      await panel.locator('.ai-form-fill-check input').check()
      await expect(panel.locator('.ai-form-fill-btn-primary')).toContainText('4')
      expect(await fields(page)).toEqual(initial)
      await panel.locator('.ai-form-fill-btn-primary').click()
      await expect(panel).toBeHidden()
      expect(await fields(page)).toEqual(['上海','2025-02-28','2','1280.50'])
      await page.locator('#expense input[name=people]').fill('5')
      await page.locator('.ai-form-fill-toast-btn').click()
      expect(await fields(page)).toEqual(['','2025-02-18','5',''])
    })
  }
  test('Escape leaves the host untouched and tab stays in the preview',async({page})=>{
    const panel=page.locator('.ai-form-fill-dialog')
    await expect(panel).toBeFocused()
    await page.keyboard.press('Shift+Tab')
    await expect(panel.locator('.ai-form-fill-btn-primary')).toBeFocused()
    await page.keyboard.press('Tab')
    await expect(panel.locator('.ai-personalize-close')).toBeFocused()
    await panel.locator('.ai-form-fill-problems').click()
    await expect(panel.locator('.ai-form-fill-editor').first()).toBeFocused()
    await panel.locator('.ai-form-fill-editor').first().fill('2025-02-28')
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    expect(await fields(page)).toEqual(initial)
    await expect(page.locator('.ai-footer-textarea')).toBeFocused()
    await expect(page.locator('.ai-form-fill-toast')).toHaveCount(0)
  })
  test('replacing the form after preview does not authorize any writes to the new one',async({page})=>{
    await page.locator('#expense').evaluate(form=>form.replaceWith(form.cloneNode(true)))
    await page.locator('.ai-form-fill-btn-primary').click()
    await expect(page.locator('.ai-form-fill-toast')).toBeVisible()
    expect(await fields(page)).toEqual(initial)
    await expect(page.locator('.ai-form-fill-toast-btn')).toHaveCount(0)
  })
})
