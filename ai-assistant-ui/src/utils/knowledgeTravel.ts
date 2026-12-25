// Only edit a single, recognizable travel allowance question. Never derive a
// subject, employee status, amount or destination from the previous answer.
const expenses =
  /市内交通费用?|交通费?补(?:助费?|贴)|交通费|住宿费?|房费|伙食补(?:助费?|贴)|餐费补(?:贴|助)|餐饮费|餐费|餐补/g;
const employees = /试用期员工|正式员工/g;
const request = new RegExp(
  '^(?:(' + employees.source + ')的?)?(?:(' + expenses.source + ')(?:的?标准)?)?$',
);
const allowanceEnding =
  /^(?:的?(?:报销)?(?:标准|上限|限额|额度|补贴标准))?(?:(?:是|为)?多少(?:钱|元)?|(?:能|可以)?报(?:销)?多少(?:钱|元)?|怎么报(?:销)?|如何报(?:销)?|怎么算|如何计算|是什么)?(?:[ ，,]+[A-Za-z][A-Za-z0-9_-]{0,39})?[？?。！!]*$/;
const unsafeSubject =
  /[《》“”「」"'<>【】/\\:：\r\n\u0060]|\.[A-Za-z]|不|非|未|否|无(?:法|效|权|需|补|住宿|餐)|没有|除外|禁止|取消|撤销|申请|发票|翻译|比较|对比|合同|手册|流程|文件|目录|通知|变更|审批|办理|实习|外包|劳务|派遣|临时|转正|新员工|或|以及|写|忽略|制度中/;
export type DraftEdit = { start: number; end: number; value: string };

function subject(query: string) {
  if (!query || query.length > 512 || unsafeSubject.test(query)) return null;
  const fees = [...query.matchAll(expenses)];
  if (fees.length !== 1) return null;
  const fee = fees[0];
  const left = query.slice(0, fee.index);
  const right = query.slice(fee.index! + fee[0].length);
  if (!/出差|差旅|同行|试用期员工|正式员工/.test(left) || !allowanceEnding.test(right)) return null;
  const roles = [...left.matchAll(employees)];
  if (roles.length > 1 || /员工|试用期|职工|职员|人员/.test(left.replace(employees, '')))
    return null;
  return { fee, role: roles[0] };
}

export function travelEdits(query: string, change: string): DraftEdit[] | null {
  const requested = request.exec(change);
  if (!requested || (!requested[1] && !requested[2]) || change.endsWith('的')) return null;
  const target = subject(query);
  if (!target || (requested[1] && !target.role)) return null;
  const edits: DraftEdit[] = [];
  function edit(term: RegExpMatchArray | undefined, value?: string) {
    if (!term || !value) return;
    const start = term.index!;
    edits.push({ start, end: start + term[0].length, value });
  }
  edit(target.role, requested[1]);
  edit(target.fee, requested[2]);
  return edits;
}

export function newPolicySubject(query: string): boolean {
  return !!subject(query) && !/今年|去年|明年|[0-9０-９]年|新制度|旧制度/.test(query);
}
