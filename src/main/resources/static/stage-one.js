'use strict';

const evidenceLabels = {
  COMPLETED: '已完成', FAILED: '失败', CANCELLED: '已取消', AWAITING_APPROVAL: '等待授权',
  REVIEW: '待复核', VERIFIED: '验收通过', UNVERIFIED: '未独立验收', OBSERVED: '已观察',
  RESULT_ONLY: '仅结果', SUMMARY: '决策摘要', TRACE: '含工具观察', UNKNOWN: '未知',
  APPLIED: '采用', PARTIAL: '部分采用', SKIPPED: '未采用', APPROVED: '已确认',
  MISSING_TASK: '缺少目标', MISSING_DECISION: '缺少实际动作或依据', MISSING_OUTCOME: '缺少结果',
  AMBIGUOUS_EVENTS: '起止事件有歧义', PLACEHOLDER: '忽略模板动作', INVALID_LINK: '引用无效',
  HOST_CHECK_FAILED: '宿主有未通过的检查', HOST_CLAIM: '宿主自报检查', NO_INDEPENDENT_CHECK: '没有独立复核', NO_TOOL_EVENTS: '无工具记录',
  EXTRACTED_FROM_OUTCOME: '动作提取自结果原句', EVIDENCE_TOO_LARGE: '关键材料超限',
  UNKNOWN_INDEPENDENCE: '独立性未知', COMPRESSED: '长轨迹已压缩', CLIENT_TRUNCATED: '客户端截断',
  BOUNDARY_ONLY: '仅有反例'
};
const explain = value => evidenceLabels[value] || statuses[value] || memoryLabel(value);
const totals = values => Object.entries(values).map(([key, count]) => explain(key) + ' ' + count).join(' · ') || '—';

function evidenceCard(sample) {
  const body = element('div', null, 'memory-details');
  body.append(element('p', sample.summary || '缺少任务摘要', 'memory-summary'), memoryFacts([
    ['轨迹', sample.traceId + ' / r' + sample.revision],
    ['宿主', [sample.agentType, sample.agentVersion, sample.channel].join(' / ')],
    ['执行与验收', [sample.status, sample.verdict, sample.completeness].map(explain).join(' · ')],
    ['交付结果', sample.outcome || '—'],
    ['工具记录', '保留 ' + sample.tools.length + ' / ' + sample.toolCount + '，失败 ' + sample.failures + '，已关联恢复 ' + sample.recovered],
    ['记录说明', sample.reasons.map(explain).join('，') || '—'],
    ['验收记录', sample.review && [sample.review.reviewer, sample.review.evidenceRef, sample.review.reason].join(' · ')]
  ]));
  if (sample.decisions.length) body.append(table(['编号', '依据', '动作', '调用'], sample.decisions.map((d, i) =>
    [i + 1, d.basis, d.action, memoryCode(d.toolCallId)])));
  if (sample.tools.length) {
    const tools = element('details');
    tools.append(element('summary', '归纳保留的工具观察'), table(['调用', '能力', '成功', '回应', '观察'], sample.tools.map(t =>
      [memoryCode(t.call), t.capability, t.successful == null ? '未知' : t.successful ? '是' : '否', t.respondsTo, t.observation])));
    body.append(tools);
  }
  return body;
}

function field(body, title, tag = 'input') {
  const label = element('label', title);
  const control = element(tag);
  control.required = true;
  label.append(control);
  body.append(label);
  return control;
}

async function openEvidence(id, back) {
  const path = memoryTracePath + '/' + encodeURIComponent(id);
  const sample = await api(path + '/evidence');
  const body = evidenceCard(sample);
  body.prepend(button('返回轨迹', back));
  body.append(element('h3', '独立验收'), element('p', '请对照原始交付物或独立测试结果复核。提交后将重新排队归纳。', 'sub'));
  const verdict = field(body, '验收结论', 'select');
  for (const item of ['REVIEW', 'FAILED', 'VERIFIED']) verdict.add(new Option(explain(item), item));
  const checks = new Map([['business', '业务目标已达成']]);
  for (const c of sample.constraints) {
    if (c.level === 'REQUIRED') checks.set(c.id === 'business' ? 'constraint.business' : c.id, memoryLabel(c.code) + ' 已满足（' + c.id + '）');
  }
  const inputs = [];
  for (const [id, text] of checks) {
    const label = element('label', text, 'check-line');
    const box = element('input');
    box.type = 'checkbox';
    label.prepend(box);
    body.append(label);
    inputs.push({id, box});
  }
  const reviewer = field(body, '复核人');
  const evidenceRef = field(body, '验收记录编号');
  const reason = field(body, '判断依据');
  show('证据与验收', body, async () => {
    const data = {revision: sample.revision, reviewVersion: sample.review?.version || 0, verdict: verdict.value,
      reviewer: reviewer.value.trim(), evidenceRef: evidenceRef.value.trim(), reason: reason.value.trim()};
    if (data.verdict === 'VERIFIED') {
      if (inputs.some(item => !item.box.checked)) throw new Error('通过验收前请逐项核对业务目标和硬性约束。');
      data.checks = inputs.map(({id}) => ({id, result: 'PASS'}));
    }
    await api(path + '/reviews', {method: 'POST', body: data});
    await refresh();
    notice('已保存验收记录，来源重新进入归纳队列。');
  }, '提交验收');
}

function reviewPath(skill) {
  return '/skill-admin/versions/' + encodeURIComponent(skill.id) + '/' + skill.version;
}

function reviewMaterial(body, details, readOnly = false) {
  const {version, review, evidence, approval, reviewKey, revocation} = details;
  const skill = version.skill;
  const scenario = scenarioEditor(body, version, reviewPath(skill), reviewKey, readOnly);
  body.append(element('h3', 'Skill 正文'), element('pre', skill.content));
  if (revocation) body.append(element("p","已撤销 · "+revocation.reviewer+" · "+revocation.reason,"inline-error"));
  if (approval) body.append(element('p', explain(approval.result) + ' · ' + approval.reason));
  if (approval?.rules) {
    body.append(element('p', '审核人 ' + approval.reviewer), table(['规则', '动作依据', '回退依据'],
      approval.rules.map(item => [item.ruleId, item.actionRef || '已验收来源', item.fallbackRef])));
  }
  if (review) {
    body.append(memoryFacts([['归纳模型', review.modelVersion], ['提示词', review.promptVersion],
      ['发布基线', review.baseline ? 'v' + review.baseline : '首版'], ['规则变化', review.changes.join('，') || '无'],
      ['待解决冲突', review.conflicts.join('，') || '无']]));
    body.append(element('h3', '规则依据'), element('p', '独立根数只统计身份和业务根均已知的来源。验收结论仅针对所引用的任务，回退建议需单独核对。', 'sub'));
    body.append(table(['规则', '独立根 / 已验收根', '根未知', '反例', '来源与决策'], review.support.map(s => {
      const rule = review.spec.rules.find(r => r.id === s.ruleId);
      const refs = rule.evidence.map(e => '来源 ' + e.source + ' · ' +
        [...e.decisions.map(i => '决策 ' + i), ...e.calls].join('、')).join('，');
      return [textWithSub(s.ruleId, explain(s.level)), s.roots + ' / ' + s.verifiedRoots, s.unknownRoots, s.counterexamples, refs];
    })));
    evidence.forEach((sample, index) => {
      const info = element('details');
      info.append(element('summary', '来源 ' + (index + 1) + ' · ' + sample.summary), evidenceCard(sample));
      body.append(info);
    });
  } else if (!version.git) {
    body.append(element('p', '旧版来源 ' + version.sources.map(s => s.traceId).join('、'), 'code'));
  }
  return scenario;
}

function publishBlock({version: {skill, git}, review}) {
  if (!skill.usageScenario?.trim()) return '请先在单条审核中保存使用场景';
  if (review?.conflicts.length) return '存在未解决的规则冲突';
  if (git) {
    const missing = git.required.filter(name => !git.files.some(file => file.path === name));
    if (missing.length) return '缺少必要附件，须驳回后重新导入 · ' + missing.join('，');
  }
}

async function openSkillReview(skill) {
  const path = reviewPath(skill);
  const details = await api(path + '/review');
  const {version, approval, reviewKey} = details;
  const body = element('div', null, 'memory-details');
  skill = version.skill;
  const scenario = reviewMaterial(body, details);
  const pending = version.status === 'DRAFT' && !approval;
  if (pending) body.append(button('驳回草稿', () => {
    const panel = element('div', null, 'memory-details');
    panel.append(button('返回审核', () => openSkillReview(skill)));
    const reason = field(panel, '驳回原因（最多 240 字）', 'textarea');
    show('驳回 ' + skill.title, panel, async () => {
      await api(path + '/reject', {method: 'POST', body: {reason: reason.value.trim(), reviewKey}});
      await refresh();
      notice('已驳回该版本，保留审核记录。');
    }, '确认驳回');
  }, 'danger'));
  const blocked = pending && publishBlock(details);
  if (blocked) body.append(element('p', blocked, 'inline-error'));
  const publish = pending && !blocked;
  const reviewer = publish && field(body, '审核人');
  const confirmation = publish && publishFields(body, details);
  if (publish) body.append(element('p', '确认发布后，其他 Agent 可以读取此版本。'));
  show(skill.title + ' v' + skill.version, body, publish ? async () => {
    if (scenario.value.trim() !== skill.usageScenario) throw new Error('请先保存变更并重新审核');
    await api(path + '/publish', {method: 'POST', body: confirmation(reviewer.value.trim())});
    await refresh();
    notice('已发布 ' + skill.title + ' v' + skill.version + '。');
  } : null, '确认发布');
}

function dependencyCheck(body, text) {
  const label = element('label', null, 'check-line');
  const box = element('input');
  box.type = 'checkbox';
  box.required = true;
  label.append(box, document.createTextNode(text));
  body.append(label);
  return box;
}

function publishFields(body, {version, review, reviewKey}, batchDependencyCheck) {
  let dependencies;
  if (version.git && (version.git.otherFiles || version.git.dependencies)) {
    if (batchDependencyCheck) {
      body.append(element('p', '需核对附件、依赖与公开范围', 'sub'));
      dependencies = batchDependencyCheck();
    } else {
      dependencies = dependencyCheck(body, '已核对必要附件、外部依赖与公开范围，确认可以独立使用');
    }
  }
  const rules = [];
  if (review) {
    body.append(element('h3', '逐条确认'), element('p',
      '对未验收的动作和每条回退，填写可复查的业务约定、版本或测试记录编号。没有依据时请暂缓发布。', 'sub'));
    for (const item of review.support) {
      const action = item.level === 'OBSERVED' ? field(body, item.ruleId + ' 的动作依据') : null;
      const fallback = field(body, item.ruleId + ' 的回退依据');
      rules.push({id: item.ruleId, action, fallback});
    }
  }
  return reviewer => ({
    confirmed: true, reviewKey, reviewer, dependenciesConfirmed: Boolean(dependencies?.checked),
    rules: review ? rules.map(item => ({ruleId: item.id, actionRef: item.action?.value.trim(), fallbackRef: item.fallback.value.trim()})) : undefined
  });
}

async function openBatchReview(skills, operation) {
  const publishing = operation === 'publish';
  const verb = publishing ? '发布' : '驳回';
  const title = '批量' + verb + '草稿';
  const loading = element('p');
  show(title, loading);
  const body = element('div', null, 'memory-details');
  const summary = element('p');
  body.append(summary);
  const shared = publishing ? field(body, '审核人') : field(body, '统一驳回原因（最多 240 字）', 'textarea');
  shared.maxLength = publishing ? 64 : 240;
  const jobs = [];
  const skipped = new Map();
  const checks = element('div');
  let dependencies;
  function batchDependencyCheck() {
    return dependencies ??= dependencyCheck(checks, '已逐份核对以上标注草稿的必要附件、外部依赖与公开范围，确认均可独立使用');
  }
  // 逐份读取当前审核材料。关闭对话框后停止加载，不提交任何决定。
  for (const skill of skills) {
    const path = reviewPath(skill);
    const label = skill.title + ' v' + skill.version;
    loading.textContent = '正在读取审核材料 ' + (jobs.length + skipped.size + 1) + ' / ' + skills.length;
    let details;
    try {
      details = await api(path + '/review');
    } catch (error) {
      skipped.set(path, label + ' · ' + error.message);
    }
    if (!loading.isConnected || !select('#dialog').open) return;
    if (!details) continue;
    const {version, approval, reviewKey} = details;
    if (version.status !== 'DRAFT' || approval) {
      skipped.set(path, label + ' · 已不在待审核状态');
      continue;
    }
    const blocked = publishing && publishBlock(details);
    if (blocked) {
      skipped.set(path, label + ' · ' + blocked);
      continue;
    }
    const panel = element('section', null, 'memory-details batch-draft');
    const materials = element('details');
    const content = element('div', null, 'memory-details');
    materials.append(element('summary', '查看正文、来源及审核材料'), content);
    materials.ontoggle = () => {
      if (materials.open && !content.childElementCount) reviewMaterial(content, details, true);
    };
    panel.append(element('h3', version.skill.title + ' v' + version.skill.version + ' · ' + version.skill.id),
      element('p', version.skill.usageScenario || '未填写使用场景', 'memory-summary'), materials);
    const payload = publishing ? publishFields(panel, details, batchDependencyCheck) : reason => ({reason, reviewKey});
    jobs.push({path, label, payload});
    body.append(panel);
  }
  if (dependencies) body.append(checks);
  summary.textContent = '已选 ' + skills.length + ' 份，将' + verb + ' ' + jobs.length + ' 份，跳过 ' + skipped.size + ' 份。'
    + (publishing && jobs.length ? '发布后其他 Agent 可以读取这些版本。' : '');
  if (skipped.size) summary.after(element('p', '本次跳过\n' + [...skipped.values()].join('\n'), 'inline-error batch-errors'));
  if (!jobs.length) {
    shared.parentElement.remove();
    show(title, body);
    return;
  }
  show(title, body, async () => {
    const value = shared.value.trim();
    if (!value) throw new Error(publishing ? '请填写审核人' : '请填写驳回原因');
    const requests = jobs.map(job => ({...job, data: job.payload(value)}));
    if (requests.some(({data}) => data.rules?.some(rule => !rule.fallbackRef || rule.actionRef === ''))) {
      throw new Error('请逐条填写动作和回退依据');
    }
    const failures = new Map();
    body.inert = true;
    for (const [i, {path, label, data}] of requests.entries()) {
      select('#submit').textContent = '正在' + verb + ' ' + (i + 1) + ' / ' + requests.length;
      try {
        await api(path + '/' + operation, {method: 'POST', body: data});
      } catch (error) {
        failures.set(path, label + ' · ' + error.message);
      }
    }
    const remaining = new Map([...skipped, ...failures]);
    await refresh({selectedDrafts: new Set(remaining.keys())});
    const result = '已' + verb + ' ' + (jobs.length - failures.size) + ' 份，失败 ' + failures.size + ' 份，跳过 ' + skipped.size + ' 份。';
    notice([result, ...remaining.values()].join('\n'), remaining.size > 0);
  }, '确认' + verb + ' ' + jobs.length + ' 份');
  if (!publishing) select('#submit').className = 'danger';
}

async function overviewPage() {
  const stats = await api('/skill-admin/overview');
  const c = stats.coverage;
  const body = element('div', null, 'memory-details overview');
  const cards = element('div', null, 'metrics');
  for (const [label, count] of [['登记轨迹', c.registered], ['收到结束记录', c.closed],
    ['可提炼方法', c.extractable], ['独立验收通过', c.verified]]) {
    const card = element('div', null, 'surface');
    card.append(element('span', label), element('strong', count));
    cards.append(card);
  }
  body.append(cards, memoryFacts([
    ['运行结果', totals(stats.status)], ['材料完整度', totals(stats.completeness)], ['业务验收', totals(stats.verdicts)],
    ['独立任务', '原始根 ID ' + stats.reportedRootIds + ' · 已知根 ' + c.knownRoots + ' · 同根追加轨迹 ' + c.repeated + ' · 根未知 ' + c.unknownRoots],
    ['材料排除原因', totals(stats.omissions)],
    ['已结束且命中 Skill', c.matched + '（' + totals(c.adoption) + '）']
  ]), element('h3', '宿主与接入方式'),
  table(['宿主 / 版本 / 通道', '登记', '结束', '有决策', '可提炼', '已复核', '验收通过', '命中'], Object.entries(stats.byHost)
    .map(([name, h]) => [name, h.registered, h.closed, h.decisions, h.extractable, h.reviewed, h.verified, h.matched]),
    '暂无轨迹', '未触发或未送达的任务无法统计。'),
  element('h3','摘要与正文请求'),element('p','场景目录按轮次和对象去重，正文和续页分别计数。读后跳过表示未采用，不能据此推断场景误判。','sub'),
  table(['宿主 / 版本 / 通道','组摘要','展开组','成员摘要','正文首页','续页','读后跳过'],Object.entries(stats.preview || {})
    .map(([name,m])=>[name,m.groups,m.expanded,m.offered,m.firstPages,m.continuations,m.readThenSkipped]),'暂无摘要请求','接入 PREVIEW 后显示。'),
  element('h3', '已发布版本的使用反馈'),
  table(['Skill 版本', '命中且已结束', '采用情况', '验收通过'], Object.entries(stats.skillUsage)
    .map(([name, h]) => [name, h.closed, totals(h.adoption), h.verified]), '暂无使用反馈', ''),
  element('h3', '归纳与审核'), memoryFacts([
    ['版本', totals(stats.versions)], ['任务类型', totals(stats.byType)],
    ['结构化版本', stats.structured + ' · 单一来源 ' + stats.singleSource + ' · 含冲突 ' + stats.withConflicts],
    ['审核', totals(stats.approval)], ['调用模型', stats.model.calls + ' 次 · 失败 ' + stats.model.errors + ' 次 · 平均 ' + Math.round(stats.model.avgMillis) + ' 毫秒'],
    ['模型与提示词', totals(stats.model.versions)],
    ['Token 用量', stats.model.tokenReports ? stats.model.tokens + '（' + stats.model.tokenReports + ' 次返回用量）' : '无用量报告'],
    ['原始事件大小', stats.eventBytes + ' 字节']
  ]), table(['日期', '首次生成', '新增版本'], stats.daily.map(d => [d.DAY_KEY, d.NEW_COUNT, d.UPDATE_COUNT]), '暂无归纳结果', ''),
  element('h3', '近期未提炼记录'), table(['轨迹', '原因'], stats.unassigned.map(u =>
    [button(u.traceId, () => openMemoryTrace(u.traceId)), explain(u.reason)]), '暂无未提炼记录', ''),
  element('h3', '近期驳回'), table(['Skill', '原因'], stats.rejections.map(r =>
    [r.id + ' v' + r.version, r.reason]), '暂无驳回记录', ''));
  return body;
}
