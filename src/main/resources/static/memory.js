// Skill Memory 页面脚本：负责经验检索、轨迹查看和数据管理界面。
'use strict';

const memoryLabels = {
  PENDING: '待处理', WAITING: '等待任务结束事件', INCOMPLETE: '证据不完整', SAMPLED: '已入样', REPLAY: '回放',
  REJECTED: '已拒绝', REVOKED: '已撤回', RETRY: '待重试',
  HOST_TRACE_LINKED: '已关联宿主轨迹', MISMATCH: '轨迹引用不匹配', UNLINKED: '未关联宿主轨迹',
  HOST: '宿主', SCRIPT: '脚本', REQUIRED: '硬性要求', PREFERENCE: '偏好',
  USE_PASTED_TEXT_ONLY: '只使用粘贴文本', PRESERVE_LINE_BREAKS: '保留换行',
  COLLAPSE_LINE_BREAKS: '折叠换行', RETURN_RESULT_ONLY: '只返回结果',
  TASK_STARTED: '任务开始', MODEL_REQUEST: '模型请求', MODEL_RESPONSE: '模型响应', TOOL_RESULT: '工具结果',
  SKILL_STARTED: 'Skill 调用', SKILL_RESULT: '平台回执', SKILL_OBSERVATION: '脚本观测', TASK_COMPLETED: '任务完成'
};
const memoryTracePath = '/memory-admin/traces';
const memoryTaskPath = '/memory-admin/task-contexts';
const memoryCode = (value) => value ? element('span', value, 'code') : '—';
memoryLabels.ORGANIZED = '已归纳';
const memoryLabel = (value) => memoryLabels[value] || value || '—';

async function memoryPage() {
  const section = element('div', null, 'memory-page');
  const controls = element('div', null, 'controls');
  const list = element('div');
  const taskTab = button('任务上报', () => render('task', 0));
  const traceTab = button('全部轨迹', () => render('trace', 0));
  let request = 0;

  async function render(kind, offset) {
    const current = ++request;
    const path = kind === 'task' ? memoryTaskPath : memoryTracePath;
    let data;
    try { data = await api(path + '?offset=' + offset); }
    catch (error) {
      if (current !== request) return;
      if (error.status !== 404) throw error;
      section.replaceChildren(table([], [], '采集记录不可用', '请确认当前部署已启用 Skill Memory 并包含管理接口。'));
      return;
    }
    if (current !== request) return;
    taskTab.setAttribute('aria-pressed', kind === 'task');
    traceTab.setAttribute('aria-pressed', kind === 'trace');
    const rows = data.items.map(item => kind === 'task' ? [
      textWithSub(item.context.task.summary, item.taskContextId), item.context.intent,
      item.context.constraints.length, button('查看任务', () => openMemoryTask(item.taskContextId))
    ] : memoryTraceRow(item));
    const view = kind === 'task'
      ? table(['任务描述', '意图', '约束数', '操作'], rows, '暂无任务上报', '外部 Agent 提交的任务将在这里显示。')
      : memoryTraces(rows);
    controls.replaceChildren(taskTab, traceTab, memoryLookup(kind));
    list.replaceChildren(view, memoryPaging(offset, data.nextOffset, (next) => render(kind, next)));
  }

  section.append(controls, list);
  await render('task', 0);
  return section;
}

function memoryLookup(kind) {
  const taskMode = kind === 'task';
  const form = element('form', null, 'memory-lookup');
  const input = element('input');
  input.setAttribute('aria-label', taskMode ? '任务上下文 ID' : '轨迹 ID');
  input.placeholder = input.getAttribute('aria-label');
  input.maxLength = 120;
  input.required = true;
  const submit = element('button', '按 ID 查看');
  form.append(input, submit);
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    const id = input.value.trim();
    if (!id) return;
    submit.disabled = true;
    try { await (taskMode ? openMemoryTask(id) : openMemoryTrace(id)); }
    catch (error) { notice(error.message, true); }
    finally { submit.disabled = false; }
  });
  return form;
}

function memoryPaging(offset, next, load) {
  const nav = element('div', null, 'memory-pagination');
  if (offset > 0) nav.append(button('上一页', () => load(Math.max(0, offset - 25))));
  if (next != null) nav.append(button('下一页', () => load(next)));
  return nav;
}

function memoryTraceRow(item, back) {
  return [memoryCode(item.id), memoryCode(item.root), item.intent, memoryLabel(item.state),
    new Date(item.updated).toLocaleString(), button('查看轨迹', () => openMemoryTrace(item.id, back))];
}

function memoryTraces(rows) {
  return table(['轨迹 ID', '根任务 ID', '意图', '状态', '更新时间', '操作'], rows,
    '暂无轨迹', '宿主或脚本上报后，轨迹将在这里显示。');
}

async function openMemoryTask(id) {
  const turn = generation;
  const path = memoryTaskPath + '/' + encodeURIComponent(id);
  const [task, traces, reports] = await Promise.all([
    api(path), api(path + '/traces'), api(path + '/decision-summaries')
  ]);
  if (generation !== turn) return;
  const body = element('div', null, 'memory-details');
  body.append(element('p', task.task.summary, 'memory-summary'), memoryFacts([
    ['任务上下文 ID', id], ['报告 ID', task.reportId], ['任务意图', task.intent], ['输入引用', task.task.inputRef]
  ]));
  body.append(element('h3', '用户约束'), table(['约束', '类型', '约束 ID'], task.constraints.map(item => [
    memoryLabel(item.code), memoryLabel(item.level), memoryCode(item.id)
  ]), '未上报用户约束', ''));
  const back = () => openMemoryTask(id);
  body.append(element('h3', '关联轨迹'), memoryTraces(traces.map(item => memoryTraceRow(item, back))));
  const reportsList = element('div');
  body.append(element('h3', '决策摘要'), reportsList);

  function showReports(data, offset) {
    reportsList.replaceChildren(table(['报告 ID', '结果摘要', '操作'], data.items.map(item => [
      memoryCode(item.reportId), item.outcome, button('查看摘要', () => openMemoryDecision(path, item.reportId, back))
    ]), '暂无决策摘要', ''), memoryPaging(offset, data.nextOffset, async (next) => {
      const page = await api(path + '/decision-summaries?offset=' + next);
      showReports(page, next);
    }));
  }
  showReports(reports, 0);
  show('任务详情', body);
}

async function openMemoryDecision(path, report, back) {
  const result = await api(path + '/decision-summaries/' + encodeURIComponent(report));
  const body = element('div', null, 'memory-details');
  body.append(button('返回任务', back), element('p', result.outcome, 'memory-summary'), memoryFacts([
    ['报告 ID', result.reportId], ['轨迹 ID', result.traceId]
  ]));
  if (result.traceId) {
    body.append(button('查看关联轨迹', () => openMemoryTrace(result.traceId, () => openMemoryDecision(path, report, back))));
  }
  body.append(table(['实际动作', '可观察依据', '工具调用 ID'], result.decisions.map(item => [
    item.action, item.basis, memoryCode(item.toolCallId)
  ]), '暂无决策条目', ''));
  show('决策摘要', body);
}

async function openMemoryTrace(id, back) {
  const turn = generation;
  const events = await api(memoryTracePath + '/' + encodeURIComponent(id));
  if (generation !== turn) return;
  const body = element('div', null, 'memory-details');
  if (back) body.append(button('返回上一级', back));
  if (events.length) body.append(button('查看证据与验收', () => openEvidence(id, () => openMemoryTrace(id, back)), 'primary'));
  body.append(memoryFacts([['轨迹 ID', id], ['根任务 ID', events[0]?.event.rootRequestId]]));
  body.append(table(['序号 / 轮次', '事件', '字段'], events.map(({role, event}) => {
    const data = element('details');
    const info = event.data;
    const label = info.capabilityId || info.skillId || info.status || '查看字段';
    data.append(element('summary', label), memoryFacts([
      ['输入引用', info.inputRef], ['输出引用', info.outputRef], ['工具调用 ID', info.toolCallId]
    ].filter(([, value]) => value)), element('pre', JSON.stringify(info, null, 2)));
    return [textWithSub(String(event.sequence), info.round == null ? null : '第 ' + info.round + ' 轮'),
      textWithSub(memoryLabel(event.type), memoryLabel(role) + ' · ' + event.producerId), data];
  }), '未找到轨迹事件', '请检查轨迹 ID，或等待事件到达。'));
  show('运行轨迹', body);
}

function memoryFacts(facts) {
  const list = element('dl', null, 'memory-facts');
  for (const [label, value] of facts) {
    list.append(element('dt', label), element('dd', value ?? '—'));
  }
  return list;
}
