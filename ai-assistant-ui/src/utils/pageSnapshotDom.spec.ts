import { describe, expect, it, beforeEach } from 'vitest';
import { collectPageContextText, collectSmartPageContext } from './pageContextDom';

import {
  collectPageSnapshotMarkdown,
  isDirectPageSnapshotRequest,
  isPageSnapshotContextRequest,
} from './pageSnapshotDom';

describe('collectPageSnapshotMarkdown', () => {
  beforeEach(() => {
    document.title = '客户资料页';
    document.body.innerHTML = `
      <main>
        <h1>客户档案</h1>
        <p>用于维护客户合同和联系方式。</p>
        <label for="name">客户姓名</label>
        <input id="name" value="张三" />
        <label for="phone">电话</label>
        <input id="phone" value="13800000000" />
        <label for="token">API Token</label>
        <input id="token" name="apiToken" value="secret-token" />
        <label><input type="radio" name="gender" value="男" checked />男 / Male</label>
        <label><input type="checkbox" name="hobby" checked />系统</label>
        <select aria-label="城市"><option selected>广州</option></select>
        <table>
          <thead>
            <tr><th>合同号</th><th>金额</th></tr>
          </thead>
          <tbody>
            <tr><td>C-001</td><td>1000</td></tr>
          </tbody>
        </table>
        <button>保存</button>
        <a href="/formfill">表单填充 Demo</a>
      </main>
      <div class="ai-assistant-wrapper">
        <p>助手自己的内容不应该出现在快照里</p>
        <input aria-label="助手输入框" value="ignore me" />
      </div>
    `;
  });

  it('removes assistant content from ancestor fallbacks and keeps the live page untouched', () => {
    document.body.innerHTML =
      '<div>公开标题<div class="ai-assistant-wrapper"><div>隐藏合计</div></div></div>';
    const snapshot = collectPageSnapshotMarkdown();
    expect(snapshot).toContain('公开标题');
    expect(snapshot).not.toContain('隐藏合计');
    expect(document.body.textContent).toContain('隐藏合计');
  });

  it('skips private descendants even when a block selector points at the assistant itself', () => {
    document.body.innerHTML =
      '<div class="ai-assistant-wrapper"><table><tr><td>隐藏合计</td></tr></table></div><table><tr><td>公开部门</td></tr></table>';
    for (const collect of [collectPageContextText, collectSmartPageContext]) {
      for (const selector of ['table', 'body', 'td']) {
        const text = collect({ blocks: [{ selector, label: '示例' }] });
        expect(text).toContain('公开部门');
        expect(text).not.toContain('隐藏合计');
      }
      expect(
        collect({ blocks: [{ selector: '.ai-assistant-wrapper', label: '无' }] }),
      ).not.toContain('隐藏合计');
    }
  });

  it('omits nested private text in host summary and table cells', () => {
    document.body.innerHTML =
      '<main data-ai-page-summary><table><tr><td>表头</td></tr><tr><td>公开部门<div class="ai-assistant-wrapper"><table><tr><td>隐藏合计</td></tr></table></div></td></tr></table></main>';
    const text = collectPageSnapshotMarkdown();
    expect(text).toContain('公开部门');
    expect(text).not.toContain('隐藏合计');
  });

  it('formats visible page text, form values, and actions', () => {
    const md = collectPageSnapshotMarkdown();

    expect(md).toContain('# 当前页面内容');
    expect(md).toContain('客户档案');
    expect(md).toContain('- 客户姓名: 张三');
    expect(md).toContain('- 电话: 13800000000');
    expect(md).toContain('- 城市: 广州');
    expect(md).toContain('- 男 / Male: 男');
    expect(md).toContain('- 系统: 已勾选');
    expect(md).toContain('- 保存');
    expect(md).toContain('表单填充 Demo');
  });

  it('summarizes page structure and table rows for page understanding', () => {
    const md = collectPageSnapshotMarkdown();

    expect(md).toContain('## 页面概览');
    expect(md).toContain('- 表格: 1 个');
    expect(md).toContain('## 表格');
    expect(md).toContain('| 合同号 | 金额 |');
    expect(md).toContain('| C-001 | 1000 |');
  });

  it('hides sensitive field values and strips assistant DOM', () => {
    const md = collectPageSnapshotMarkdown();

    expect(md).toContain('- API Token: [已隐藏]');
    expect(md).not.toContain('secret-token');
    expect(md).not.toContain('助手自己的内容');
    expect(md).not.toContain('ignore me');
  });
});

describe('page snapshot intent detection', () => {
  it('detects direct page content requests', () => {
    expect(isDirectPageSnapshotRequest('当前页面有什么内容？')).toBe(true);
    expect(isDirectPageSnapshotRequest('/page')).toBe(true);
  });

  it('detects analysis requests that need page context', () => {
    expect(isPageSnapshotContextRequest('分析当前页面内容')).toBe(true);
  });
});
