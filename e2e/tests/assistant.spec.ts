import { test, expect } from '@playwright/test'

test.describe('AI Assistant Widget', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/')
    await page.waitForSelector('.ai-fab')
  })

  test('FAB is visible on page load', async ({ page }) => {
    await expect(page.getByRole('heading', { name: 'AI Assistant E2E Playground' })).toBeVisible()
    const fab = page.locator('.ai-fab')
    await expect(fab).toBeVisible()
  })

  test('clicking FAB opens panel', async ({ page }) => {
    await page.click('.ai-fab')
    await expect(page.locator('.ai-panel')).toBeVisible()
    await expect(page.locator('.ai-header')).toBeVisible()
  })

  test('mobile panel fits the visible viewport and locks background scrolling', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 812 })
    await page.click('.ai-fab')

    await expect(page.locator('html')).toHaveCSS('overflow-y', 'hidden')
    await expect(page.locator('body')).toHaveCSS('overflow-y', 'hidden')
    const geometry = await page.locator('.ai-panel').evaluate((panel) => {
      const rect = panel.getBoundingClientRect()
      return {
        left: rect.left,
        right: rect.right,
        top: rect.top,
        bottom: rect.bottom,
        viewportWidth: document.documentElement.clientWidth,
        viewportHeight: document.documentElement.clientHeight,
      }
    })
    expect(geometry.left).toBe(0)
    // The collapsed sheet keeps the host page visible. Expansion must still fill it.
    expect(geometry.top).toBeGreaterThan(geometry.viewportHeight / 2)
    expect(Math.abs(geometry.right - geometry.viewportWidth)).toBeLessThanOrEqual(1)
    expect(Math.abs(geometry.bottom - geometry.viewportHeight)).toBeLessThanOrEqual(1)

    const touchTargets = await page.locator('.ai-panel').evaluate((panel) => {
      const selectors = [
        '.ai-header-actions button',
        '.ai-quick-toggle',
        '.ai-mode-segment',
        '.ai-model-picker-trigger',
        '.ai-page-context-badge',
        '.ai-attach-image',
        '.ai-mic',
        '.ai-voice-loop',
        '.ai-tools-toggle',
        '.ai-send',
      ]
      return Array.from(panel.querySelectorAll<HTMLButtonElement>(selectors.join(',')))
        .filter((button) => button.getBoundingClientRect().width > 0)
        .map((button) => ({
          className: button.className,
          height: button.getBoundingClientRect().height,
        }))
    })
    expect(touchTargets.length).toBeGreaterThan(0)
    expect(touchTargets.filter((target) => target.height < 32)).toEqual([])

    await page.locator('.ai-panel-expand').click()
    await expect.poll(() => page.locator('.ai-panel').boundingBox()).toMatchObject({
      x: 0, y: 0, width: 375, height: 812,
    })
    await page.locator('.ai-panel-expand').click()

    await page.click('.ai-close')
    await expect(page.locator('html')).not.toHaveCSS('overflow-y', 'hidden')
    await expect(page.locator('body')).not.toHaveCSS('overflow-y', 'hidden')

    await page.setViewportSize({ width: 768, height: 1024 })
    await expect
      .poll(async () => (await page.locator('.ai-fab').boundingBox())?.x ?? 0)
      .toBeGreaterThan(680)
  })

  test('grows from the keyboard-opened composer, keeps the bottom edge and restores focus', async ({page}) => {
    await page.route('**/ai-assistant/stream', route => route.fulfill({
      contentType: 'text/event-stream', body:'data: First answer\n\ndata: [DONE]\n\n',
    }))
    const fab = page.locator('.ai-fab')
    await fab.press('Enter')
    const input = page.locator('.ai-footer-textarea')
    await expect(input).toBeFocused()
    const panel = page.locator('.ai-panel')
    const initial = (await panel.boundingBox())!
    expect(initial.height).toBeLessThan(260)
    await input.fill('Draft')
    await page.locator('.ai-suggestion').nth(1).click()
    await expect(input).toHaveValue(/\nDraft$/)
    await expect(page.locator('.ai-msg')).toHaveCount(0)
    await input.press('Enter')
    await expect(page.locator('.ai-msg.assistant')).toContainText('First answer')
    await expect(page.locator('.ai-suggestion')).toHaveCount(3)
    await expect.poll(async () => (await panel.boundingBox())!.height).toBeGreaterThan(initial.height+50)
    const grown = (await panel.boundingBox())!
    expect(Math.abs(grown.y+grown.height-initial.y-initial.height)).toBeLessThan(2)
    await page.locator('.ai-suggestion').first().click()
    await expect(input).not.toHaveValue('')
    await expect(page.locator('.ai-msg.user')).toHaveCount(1)
    await page.keyboard.press('Escape')
    await expect(fab).toBeFocused()
  })

  test('follows a large reply unless the reader has scrolled up', async ({page}) => {
    let release!: () => void
    let hold = Promise.resolve()
    await page.route('**/ai-assistant/stream', async route => {
      await hold
      await route.fulfill({
        contentType:'text/event-stream',
        body:'data: ' + 'A very long response. '.repeat(80) + 'End of answer\n\ndata: [DONE]\n\n',
      })
    })
    await page.locator('.ai-fab').click()
    const input = page.locator('.ai-footer-textarea')
    const body = page.locator('.ai-body')
    const gap = () => body.evaluate(el => el.scrollHeight-el.clientHeight-el.scrollTop)
    for (const text of ['First question', 'Follow-up', 'Another question']) {
      hold = new Promise<void>(resolve => {release=resolve})
      await input.fill(text)
      await input.press('Enter')
      await expect(page.locator('.ai-msg-stop')).toBeVisible()
      await expect.poll(gap).toBeLessThan(3)
      const reading = text === 'Another question'
      if (reading) {
        await body.evaluate(el => { el.scrollTop=0 })
        await expect.poll(gap).toBeGreaterThan(300)
      }
      release()
      await expect(page.locator('.ai-msg-stop')).toHaveCount(0)
      await expect(page.locator('.ai-msg.assistant').last()).toContainText('End of answer')
      if (reading) {
        await expect(page.locator('.ai-scroll-bottom-btn')).toBeVisible()
        expect(await body.evaluate(el => el.scrollTop)).toBeLessThan(3)
      } else {
        await expect.poll(gap).toBeLessThan(3)
      }
    }
  })

  test('reduced motion disables decorative shell animations', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' })
    await page.reload()
    await page.waitForSelector('.ai-fab')
    await expect
      .poll(() =>
        page.locator('.ai-fab').evaluate((el) => getComputedStyle(el, '::before').animationName),
      )
      .toBe('none')

    await page.click('.ai-fab')
    await expect(page.locator('.ai-code-wall-canvas')).toBeHidden()
    await expect
      .poll(() =>
        page.locator('.ai-panel').evaluate((el) => getComputedStyle(el, '::after').animationName),
      )
      .toBe('none')
  })

  test('opens the attachment chooser from the composer tools', async ({page}) => {
    await page.locator('.ai-fab').click()
    await page.locator('.ai-tools-trigger').click()
    const attachment = page.locator('.ai-attach-file')
    await expect.poll(() => attachment.evaluate((el) => {
      const rect = el.getBoundingClientRect()
      return el.contains(document.elementFromPoint(rect.x + rect.width / 2, rect.y + 3))
    })).toBe(true)
    const chooser = page.waitForEvent('filechooser')
    await page.locator('.ai-attach-file').click()
    await (await chooser).setFiles({ name:'notes.txt', mimeType:'text/plain', buffer:Buffer.from('test') })
    await expect(page.locator('.ai-pending-file-name')).toHaveAttribute('title', 'notes.txt')
  })

  test('close button closes panel', async ({ page }) => {
    await page.click('.ai-fab')
    await expect(page.locator('.ai-panel')).toBeVisible()
    await page.click('.ai-close')
    await expect(page.locator('.ai-panel')).not.toBeVisible()
  })

  test('textarea accepts input', async ({ page }) => {
    await page.click('.ai-fab')
    const textarea = page.locator('.ai-footer-textarea')
    await textarea.fill('Hello, AI!')
    await expect(textarea).toHaveValue('Hello, AI!')
  })

  test('a model lookup failure leaves the composer usable and settings available', async ({page}) => {
    await page.route('**/ai-assistant/models', route => route.fulfill({status:503, json:{success:false}}))
    await page.reload()
    await page.locator('.ai-fab').click()
    await expect(page.locator('.ai-footer-textarea')).toBeEditable()
    await page.locator('.ai-header-settings').click()
    await page.locator('.ai-settings-more').click()
    await page.getByRole('menuitem').first().click()
    await expect(page.locator('.ai-conn-section')).toBeVisible()
  })

  test('opens model configuration with the keyboard and closes settings with Escape', async ({page}) => {
    await page.locator('.ai-fab').click()
    await page.locator('.ai-header-settings').press('Enter')
    await page.locator('.ai-settings-more').press('Enter')
    await page.keyboard.press('Tab')
    const config = page.locator('.ai-settings-model-config')
    await expect(config).toBeFocused()
    await config.press('Enter')
    await expect(page.locator('.ai-conn-section')).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(page.locator('.ai-settings-sheet')).toBeHidden()
  })

  test('dock appearance can be selected and survives reopening settings', async ({page}) => {
    await page.locator('.ai-fab').click()
    await page.locator('.ai-header-settings').click()
    const choices=page.getByRole('radiogroup').getByRole('radio').and(page.locator('.ai-dock-style-card'))
    await expect(choices).toHaveCount(6)
    await choices.nth(3).click()
    await page.locator('.ai-settings-close').click()
    await page.locator('.ai-header-settings').click()
    await expect(choices.nth(3)).toHaveAttribute('aria-checked','true')
  })

  test('model picker changes the active model and stays inside the panel', async ({page}) => {
    await page.route('**/ai-assistant/models', route => route.fulfill({json:{success:true,models:['alpha','beta'],defaultModel:'alpha'}}))
    await page.reload()
    await page.locator('.ai-fab').click()
    const trigger=page.locator('.ai-composer-model-trigger')
    await expect(trigger).toContainText('alpha')
    await trigger.press('ArrowDown')
    const menu=page.locator('.ai-composer-model-menu')
    await expect(menu).toBeVisible()
    const panelBounds=await page.locator('.ai-panel').boundingBox()
    const menuBounds=await menu.boundingBox()
    expect(menuBounds!.x).toBeGreaterThanOrEqual(panelBounds!.x-1)
    expect(menuBounds!.x+menuBounds!.width).toBeLessThanOrEqual(panelBounds!.x+panelBounds!.width+1)
    await page.getByRole('menuitemradio',{name:'beta'}).click()
    await expect(trigger).toContainText('beta')
    await expect(menu).toBeHidden()
  })

  test('expand button toggles fullscreen', async ({ page }) => {
    await page.click('.ai-fab')
    await page.locator('.ai-panel-expand').click()
    const wrapper = page.locator('.ai-assistant-wrapper')
    await expect(wrapper).toHaveClass(/panel-expanded/)
    await page.locator('.ai-panel-expand').click()
    await expect(wrapper).not.toHaveClass(/panel-expanded/)
  })

  test('new session button creates tab', async ({ page }) => {
    await page.click('.ai-fab')
    const sessionTabs = page.locator('.ai-session-tab')
    const tabsBefore = await sessionTabs.count()
    await page.click('.ai-new-session')
    await expect.poll(() => sessionTabs.count()).toBeGreaterThan(tabsBefore)
  })
})
