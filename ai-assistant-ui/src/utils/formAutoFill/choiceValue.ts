import type { FormField, FormFieldOption } from './scanner';

type Aliases = Record<string, string[]>;
export interface ChoicePlan {
  value: string;
  issue?: 'unknownChoice' | 'ambiguousChoice' | 'disabledChoice';
  choices: FormFieldOption[];
  selectedIndices: number[];
}

function aliasKeys(token: string, extra: Aliases) {
  const keys = new Set<string>();
  for (const dictionary of [BUILTIN_OPTION_ALIASES, extra]) {
    for (const [canonical, aliases] of Object.entries(dictionary)) {
      if (!Array.isArray(aliases)) continue;
      const key = canonical.toLowerCase();
      if (key === token) for (const a of aliases) keys.add(a.toLowerCase());
      else if (aliases.some((a) => a.toLowerCase() === token)) keys.add(key);
    }
  }
  return keys;
}

function matches(options: FormFieldOption[], token: string, extra: Aliases) {
  const exact = options.filter((o) => o.value === token || o.label === token);
  if (exact.length) return exact;
  const normalized = token.toLowerCase();
  const insensitive = options.filter(
    (o) => o.value.toLowerCase() === normalized || o.label.toLowerCase() === normalized,
  );
  if (insensitive.length) return insensitive;
  const aliases = aliasKeys(normalized, extra);
  return options.filter(
    (o) => aliases.has(o.label.toLowerCase()) || aliases.has(o.value.toLowerCase()),
  );
}

export function isChoice(
  field: FormField | null,
): field is FormField & { type: 'checkbox' | 'radio' | 'select' } {
  return (
    !!field && (field.type === 'checkbox' || field.type === 'radio' || field.type === 'select')
  );
}

function unavailable(option: HTMLOptionElement) {
  return option.disabled || !!option.closest('optgroup')?.disabled;
}

// Keep value and label together: two distinct stored values may have the same visible label.
export function describeChoice(option: FormFieldOption): string {
  return option.label && option.label !== option.value
    ? option.label + ' (' + option.value + ')'
    : option.value;
}

const separators = /[,;，；|、]/;

// An option can contain a separator itself. Check whole tokens, retaining the
// separator used, so "red,blue;green" cannot silently change a composite code.
function hasComposite(raw: string, options: FormFieldOption[], aliases: Aliases): boolean {
  const normalize = (s: string) =>
    s
      .toLowerCase()
      .split(/([,;，；|、])/)
      .map((p) => p.trim())
      .join('');
  const input = normalize(raw);
  const names = new Set(options.flatMap((o) => [o.value.toLowerCase(), o.label.toLowerCase()]));
  const candidates = new Set(names);
  for (const [key, variants] of Object.entries(aliases)) {
    if (!Array.isArray(variants)) continue;
    if (names.has(key.toLowerCase())) variants.forEach((v) => candidates.add(v));
    if (variants.some((v) => names.has(v.toLowerCase()))) candidates.add(key);
  }
  for (const candidate of candidates) {
    if (!separators.test(candidate)) continue;
    const value = normalize(candidate);
    for (let i = input.indexOf(value); i !== -1; i = input.indexOf(value, i + 1)) {
      const end = i + value.length;
      if (
        (!i || separators.test(input[i - 1])) &&
        (end === input.length || separators.test(input[end]))
      )
        return true;
    }
  }
  return false;
}

/** The button text must round-trip back to the same option, including codes containing commas. */
export function choiceTokens(field: FormField): Map<string, string | null> {
  const multi =
    field.type === 'checkbox' || (field.el instanceof HTMLSelectElement && field.el.multiple);
  const counts = new Map<string, number>();
  for (const option of field.options) {
    for (const token of new Set([option.value, option.label]))
      counts.set(token, (counts.get(token) ?? 0) + 1);
  }
  const tokens = new Map<string, string | null>();
  for (const { value, label, disabled } of field.options) {
    if (!value.trim() || disabled || tokens.has(value)) {
      tokens.set(value, null);
      continue;
    }
    const token = [value, label].find(
      (candidate) =>
        !!candidate &&
        candidate.trim() === candidate &&
        !(multi && separators.test(candidate)) &&
        counts.get(candidate) === 1,
    );
    tokens.set(value, token ?? null);
  }
  return tokens;
}

export function choiceToken(field: FormField, option: FormFieldOption): string | null {
  return choiceTokens(field).get(option.value) ?? null;
}

export function prepareChoices(field: FormField, raw: string, aliases: Aliases = {}): ChoicePlan {
  const select = field.el instanceof HTMLSelectElement ? field.el : null;
  const multiple = field.type === 'checkbox' || !!select?.multiple;
  const reject = (issue: ChoicePlan['issue']): ChoicePlan => ({
    value: raw,
    issue,
    choices: [],
    selectedIndices: [],
  });
  const parts = multiple ? raw.split(separators).map((s) => s.trim()) : [raw.trim()];
  if (parts.some((part) => !part) || parts.length > field.options.length)
    return reject('unknownChoice');
  if (parts.length > 1 && hasComposite(raw, field.options, aliases))
    return reject('ambiguousChoice');
  const values = new Set<string>();
  for (const token of parts) {
    const candidates = matches(field.options, token, aliases);
    if (!candidates.length) return reject('unknownChoice');
    if (candidates.length !== 1) return reject('ambiguousChoice');
    const option = candidates[0];
    if (!option.value.trim() || option.disabled) return reject('disabledChoice');
    if (values.has(option.value)) return reject('ambiguousChoice');
    values.add(option.value);
  }
  const nodes = select ? Array.from(select.options) : (field.els as HTMLInputElement[]);
  const selectedIndices: number[] = [];
  for (const [index, node] of nodes.entries()) {
    const wanted = values.has(node.value);
    if (
      node instanceof HTMLOptionElement &&
      unavailable(node) &&
      (wanted || (select?.multiple && node.selected))
    )
      return reject('disabledChoice');
    if (wanted) selectedIndices.push(index);
  }
  const choices = field.options.filter((option) => values.has(option.value));
  if (choices.length !== values.size || selectedIndices.length !== values.size)
    return reject('ambiguousChoice');
  return { value: choices.map(describeChoice).join(' · '), choices, selectedIndices };
}

/**
 * 内置 option alias 字典：把常见中文 → 拼音 / 英文 / 缩写双向打通，让
 * select / radio / checkbox 在用户粘贴拼音或英文时也能正确匹配到中文 option。
 * 覆盖范围（约 120 条）：4 直辖市、22 省、5 自治区、2 SAR、~50 主要城市、
 * 性别、是否、教育程度等高频选项。不包括所有 3000+ 县市；要更细可走
 * `optionAliases` host 配置。
 */
const BUILTIN_OPTION_ALIASES: Record<string, string[]> = {
  // 直辖市
  北京: ['beijing', 'bj', 'peking'],
  上海: ['shanghai', 'sh'],
  天津: ['tianjin', 'tj'],
  重庆: ['chongqing', 'cq'],
  // 省
  河北: ['hebei', 'he'],
  山西: ['shanxi', 'sx'],
  辽宁: ['liaoning', 'ln'],
  吉林: ['jilin', 'jl'],
  黑龙江: ['heilongjiang', 'hlj'],
  江苏: ['jiangsu', 'js'],
  浙江: ['zhejiang', 'zj'],
  安徽: ['anhui', 'ah'],
  福建: ['fujian', 'fj'],
  江西: ['jiangxi', 'jx'],
  山东: ['shandong', 'sd'],
  河南: ['henan', 'ha'],
  湖北: ['hubei', 'hb'],
  湖南: ['hunan', 'hn'],
  广东: ['guangdong', 'gd'],
  海南: ['hainan', 'hi'],
  四川: ['sichuan', 'sc'],
  贵州: ['guizhou', 'gz-sheng'],
  云南: ['yunnan', 'yn'],
  陕西: ['shaanxi', 'sn'],
  甘肃: ['gansu', 'gs'],
  青海: ['qinghai', 'qh'],
  台湾: ['taiwan', 'tw'],
  // 自治区
  内蒙古: ['neimenggu', 'nm', 'innermongolia'],
  广西: ['guangxi', 'gx'],
  西藏: ['xizang', 'xz', 'tibet'],
  宁夏: ['ningxia', 'nx'],
  新疆: ['xinjiang', 'xj'],
  // SAR
  香港: ['xianggang', 'hk', 'hongkong'],
  澳门: ['aomen', 'mo', 'macao', 'macau'],
  // 主要城市
  广州: ['guangzhou', 'gz', 'canton'],
  深圳: ['shenzhen', 'sz'],
  杭州: ['hangzhou', 'hz'],
  南京: ['nanjing', 'nj'],
  成都: ['chengdu', 'cd'],
  武汉: ['wuhan', 'wh'],
  西安: ['xian', 'xa'],
  苏州: ['suzhou', 'su'],
  青岛: ['qingdao', 'qd'],
  长沙: ['changsha', 'cs'],
  厦门: ['xiamen', 'xm', 'amoy'],
  宁波: ['ningbo', 'nb'],
  郑州: ['zhengzhou', 'zz'],
  济南: ['jinan', 'jn'],
  合肥: ['hefei', 'hf'],
  福州: ['fuzhou', 'fz'],
  昆明: ['kunming', 'km'],
  大连: ['dalian', 'dl'],
  沈阳: ['shenyang', 'sy'],
  哈尔滨: ['haerbin', 'harbin', 'hrb'],
  长春: ['changchun', 'cc'],
  无锡: ['wuxi', 'wx'],
  温州: ['wenzhou', 'wz'],
  佛山: ['foshan', 'fs'],
  东莞: ['dongguan', 'dg'],
  // 性别
  男: ['m', 'male', 'man', '男性'],
  女: ['f', 'female', 'woman', '女性'],
  其他: ['o', 'other', 'others'],
  // 是 / 否
  是: ['yes', 'y', 'true', '1', '有'],
  否: ['no', 'n', 'false', '0', '没有', '无'],
  启用: ['enable', 'enabled', 'on'],
  停用: ['disable', 'disabled', 'off'],
  // 教育程度
  本科: ['bachelor', 'undergraduate'],
  硕士: ['master', 'msc', 'ma'],
  博士: ['phd', 'doctor', 'doctorate'],
  专科: ['associate', 'aa'],
  高中: ['highschool'],
};
