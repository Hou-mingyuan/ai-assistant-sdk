import { test, expect, type Page } from '@playwright/test'

test.use({ locale: 'en-US' })

async function state(page: Page) {
  return page
    .locator('#expense')
    .evaluate((el) =>
      Array.from(
        el.querySelectorAll<HTMLOptionElement | HTMLInputElement>('option:checked, input:checked'),
      ).map((o) => o.value),
    )
}
const original = ['rail', 'bus', 'fruit', 'hr']

test.describe('preview choice fields', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/?form-review')
    await page.evaluate(() => {
      document
        .querySelector('#app')!
        .insertAdjacentHTML(
          'afterend',
          '<form id="expense" data-ai-fillable><h2>报销偏好</h2><label>交通方式<select name="transport" multiple size="4"><option value="rail" selected>高铁</option><option value="taxi">出租车</option><option value="bus" selected>公交</option><option value="plane" disabled>飞机</option></select></label><fieldset><legend>餐食</legend><label><input name="餐食" type="checkbox" value="fruit" checked>水果</label><label><input name="餐食" type="checkbox" value="bread">面包</label><label><input name="餐食" type="checkbox" value="milk">牛奶</label></fieldset><label>部门<select name="dept"><option value="hr" selected>人事</option><option value="sales-a">销售</option><option value="sales-b">销售</option></select></label></form>',
        )
    })
    await page.locator('.ai-fab').press('Enter')
    await page
      .locator('.ai-footer-textarea')
      .fill('/fill 交通方式: 高铁、出租车\n餐食: 面包、未知\n部门: 销售')
    await page.locator('.ai-footer-textarea').press('Enter')
    await expect(page.locator('.ai-form-fill-dialog')).toBeVisible()
  })
  for (const width of [1280, 360]) {
    test(
      'resolves ambiguity, explicitly confirms and restores original sets at ' + width,
      async ({ page }) => {
        await page.setViewportSize({ width, height: 820 })
        const panel = page.locator('.ai-form-fill-dialog')
        const rows = panel.locator('tbody tr')
        const frame = panel.locator('.ai-form-fill-table-wrapper')
        expect(await frame.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
        await expect(rows).toHaveCount(3)
        await expect(rows.nth(0).locator('.ai-form-fill-note')).toContainText('出租车')
        await expect(rows.nth(1).getByRole('checkbox')).toBeDisabled()
        await expect(rows.nth(2).getByRole('checkbox')).toBeDisabled()
        await panel.locator('.ai-form-fill-check input').check()
        await expect(panel.locator('.ai-form-fill-btn-primary')).toContainText('1')
        expect(await state(page)).toEqual(original)
        const meal = rows.nth(1)
        await meal.locator('summary').click()
        await meal.getByRole('button', { name: /bread/ }).click()
        await meal.getByRole('button', { name: /milk/ }).click()
        await expect(meal.getByRole('checkbox')).not.toBeChecked()
        await expect(meal.locator('.ai-form-fill-note')).toContainText('牛奶')
        const dept = rows.nth(2)
        await dept.locator('summary').click()
        await dept.getByRole('button', { name: /sales-b/ }).click()
        expect(await frame.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
        await expect(dept.getByRole('checkbox')).not.toBeChecked()
        await expect(panel.locator('.ai-form-fill-btn-primary')).toContainText('1')
        await panel.locator('.ai-form-fill-check input').check()
        expect(await state(page)).toEqual(original)
        await panel.locator('.ai-form-fill-btn-primary').click()
        await expect.poll(() => state(page)).toEqual(['rail', 'taxi', 'bread', 'milk', 'sales-b'])
        await page.locator('.ai-form-fill-toast-btn').click()
        await expect.poll(() => state(page)).toEqual(original)
      },
    )
  }
  test('reflows immediately with reduced motion without changing the host transition', async ({
    page,
  }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' })
    const host = page.locator('#expense')
    expect(
      await host.evaluate((el) => {
        el.style.transition = 'color 1s linear'
        return getComputedStyle(el).transitionDuration
      }),
    ).toBe('1s')
    const grid = page.locator('.ai-form-fill-table-wrapper')
    for (const width of [360, 1280, 320, 1024, 375]) {
      await page.setViewportSize({ width, height: 820 })
      const layout = await grid.evaluate((el) => {
        const table = getComputedStyle(el.querySelector('table')!)
        return {
          overflow: el.scrollWidth - el.clientWidth,
          minWidth: table.minWidth,
          duration: table.transitionDuration,
        }
      })
      expect(layout.duration).toBe('0s')
      if (width <= 700) expect(layout.minWidth).toBe('0px')
      expect(layout.overflow).toBeLessThanOrEqual(1)
    }
  })

  test('does not undo a newer manual selection', async ({ page }) => {
    const panel = page.locator('.ai-form-fill-dialog')
    await panel.locator('.ai-form-fill-check input').check()
    await panel.locator('.ai-form-fill-btn-primary').click()
    await page.locator('#expense select[multiple]').selectOption(['taxi', 'bus'])
    await page.locator('.ai-form-fill-toast-btn').click()
    expect(await state(page)).toEqual(['taxi', 'bus', 'fruit', 'hr'])
  })
})

test('choose the intended recipient by visible section name using only the keyboard', async ({
  page,
}) => {
  await page.goto('/?form-review')
  await page.evaluate(() => {
    const row = (name: string) =>
      '<section data-ai-fillable aria-label="' +
      name +
      '"><label><input name="餐食" value="bread" type="checkbox">面包</label></section>'
    document
      .querySelector('#app')!
      .insertAdjacentHTML('afterend', '<form id="expense">' + row('员工') + row('访客') + '</form>')
  })
  await page.locator('.ai-fab').press('Enter')
  const chat = page.locator('.ai-footer-textarea')
  await chat.fill('/fill 餐食: 面包')
  await chat.press('Enter')
  const panel = page.locator('.ai-form-fill-dialog')
  await expect(panel).toContainText('Several fields match. Choose a destination first.')
  const picker = panel.getByRole('combobox')
  await expect(picker.locator('option')).toHaveText(['(no field)', '员工 · 餐食', '访客 · 餐食'])
  await picker.press('End')
  await expect(panel.locator('.ai-form-fill-btn-primary')).toBeDisabled()
  const meal = panel.locator('tbody input[type="checkbox"]')
  await meal.press('Space')
  await expect(page.locator('#expense input:checked')).toHaveCount(0)
  await panel.locator('.ai-form-fill-btn-primary').press('Enter')
  await expect(page.locator('section[aria-label=访客] input')).toBeChecked()
  await expect(page.locator('section[aria-label=员工] input')).not.toBeChecked()
  await page.locator('.ai-form-fill-toast-btn').press('Enter')
  await expect(page.locator('#expense input:checked')).toHaveCount(0)
})

test('a cancelled native checkbox click rolls back earlier clicks and reports failure', async ({
  page,
}) => {
  await page.goto('/?form-review')
  await page.evaluate(() => {
    document
      .querySelector('#app')!
      .insertAdjacentHTML(
        'afterend',
        '<form id="expense"><label><input type="checkbox" name="餐食" value="fruit" checked>水果</label><label><input type="checkbox" name="餐食" value="bread">面包</label></form>',
      )
    document
      .querySelector('#expense [value=bread]')!
      .addEventListener('click', (e) => e.preventDefault())
  })
  await page.locator('.ai-fab').press('Enter')
  await page.locator('.ai-footer-textarea').fill('/fill 餐食: 面包')
  await page.locator('.ai-footer-textarea').press('Enter')
  await page.locator('.ai-form-fill-check input').check()
  await page.locator('.ai-form-fill-btn-primary').click()
  await expect(page.locator('.ai-form-fill-toast')).toContainText('Filled 0 field(s) (1 failed)')
  await expect(page.locator('.ai-form-fill-toast-btn')).toHaveCount(0)
  expect(await state(page)).toEqual(['fruit'])
})

test('a long choice list supports search and returning to the preview without writing', async ({
  page,
}) => {
  await page.setViewportSize({ width: 360, height: 780 })
  await page.goto('/?form-review')
  await page.evaluate(() => {
    const options = Array.from(
      { length: 500 },
      (_, i) => '<option value="code-' + i + '">门店 ' + i + '</option>',
    ).join('')
    document
      .querySelector('#app')!
      .insertAdjacentHTML(
        'afterend',
        '<form id="expense"><label>门店<select name="store">' +
          options +
          '</select></label></form>',
      )
  })
  await page.locator('.ai-fab').press('Enter')
  await page.locator('.ai-footer-textarea').fill('/fill 门店: 未指定')
  await page.locator('.ai-footer-textarea').press('Enter')
  const panel = page.locator('.ai-form-fill-dialog')
  await panel.locator('.ai-form-fill-problems').click()
  await expect(panel.getByRole('searchbox')).toBeFocused()
  const initialCount = await panel.locator('.ai-choice-options button').count()
  expect(initialCount).toBeGreaterThan(1)
  expect(initialCount).toBeLessThanOrEqual(40)
  await panel.getByRole('searchbox').fill('missing')
  await expect(panel.getByRole('status')).toHaveText('No matching options')
  await page.keyboard.press('Escape')
  await expect(panel.getByRole('searchbox')).toHaveValue('')
  await panel.getByRole('searchbox').fill('code-499')
  const target = panel.getByRole('button', { name: /门店 499/ })
  await target.click()
  await expect(target).toHaveAttribute('aria-pressed', 'true')
  await page.keyboard.press('Escape')
  await expect(panel.locator('summary')).toBeFocused()
  await expect(panel.locator('.ai-form-fill-btn-primary')).toBeDisabled()
  await expect(page.locator('#expense select')).toHaveValue('code-0')
  await panel.locator('.ai-form-fill-check input').check()
  await panel.locator('.ai-form-fill-btn-primary').click()
  await expect(page.locator('#expense select')).toHaveValue('code-499')
  await page.locator('.ai-form-fill-toast-btn').click()
  await expect(page.locator('#expense select')).toHaveValue('code-0')
})
