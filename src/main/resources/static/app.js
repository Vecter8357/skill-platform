// Skill Platform 主页面脚本：负责技能管理、匹配执行和管理操作的界面交互。
'use strict';

const pages = {
  skills: ['Skill 版本', '审阅候选、发布版本并管理自动触发。'],
  events: ['学习事件', '查看接入方上报结果，并从成功运行记录草稿。'],
  memory: ['采集记录', '查看外部 Agent 上报的任务、运行轨迹和决策摘要。'],
  runs: ['执行记录', '查看 DAG 执行结果并处理待审批操作。'],
  match: ['匹配诊断', '用意图标识和输入检查可用的 Skill。'],
  data: ['数据管理', '查看数据量，按类别删除记录或清空平台数据。']
};
const statuses = {
  ACTIVE: '已发布', DRAFT: '草稿', CANDIDATE: '待审核候选', DISABLED: '已停用',
  PENDING: '待学习', LEARNED: '已学习', REJECTED: '已拒绝', IGNORED: '已跳过',
  QUEUED: '排队中', RUNNING: '执行中', AWAITING_APPROVAL: '等待审批',
  COMPLETED: '已完成', FAILED: '已失败', AUTO: '可自动触发', SUGGEST: '建议使用', CONFIRM: '执行前确认'
};
const select = (selector) => document.querySelector(selector);
let generation = 0;
let adminToken = '';

function element(tag, value, css) {
  const node = document.createElement(tag);
  if (value != null) node.textContent = value;
  if (css) node.className = css;
  return node;
}
function button(label, action, css) {
  const item = element('button', label, css);
  item.type = 'button';
  item.addEventListener('click', async () => {
    item.disabled = true;
    try { await action(); } catch (error) { notice(error.message, true); }
    finally { item.disabled = false; }
  });
  return item;
}
    // 统一封装 JSON 请求，集中处理鉴权头和错误响应。
async function api(path, options = {}) {
  options.headers = new Headers(options.headers);
  if (adminToken) options.headers.set('Authorization', 'Bearer ' + adminToken);
  if (options.body != null && !(options.body instanceof FormData)) {
    options.headers.set('Content-Type', 'application/json');
    options.body = JSON.stringify(options.body);
  }
  const response = await fetch('/v1' + path, options);
  if (!response.ok) {
    if (response.status === 403) select('#authorization').hidden = false;
    const details = await response.json().catch(() => ({}));
    const error = new Error(details.error || details.message || '请求失败（' + response.status + '）');
    error.status = response.status;
    throw error;
  }
  return response.json();
}
function notice(message, error = false) {
  const banner = select('#notice');
  banner.textContent = message;
  banner.toggleAttribute('data-error', error);
  banner.hidden = !message;
}
function status(value) { return element('span', statuses[value] || value, 'state state-' + value.toLowerCase()); }
function textWithSub(text, sub) {
  const value = element('span', text);
  if (sub) value.append(element('span', sub, 'sub'));
  return value;
}
function actionGroup(...actions) {
  const group = element('div', null, 'actions');
  group.append(...actions);
  return group;
}
function table(headers, rows, emptyTitle, emptyText) {
  const shell = element('div', null, 'surface');
  if (!rows.length) {
    const empty = element('div', null, 'empty');
    empty.append(element('strong', emptyTitle), element('p', emptyText));
    shell.append(empty);
    return shell;
  }
  const view = element('table');
  const head = view.createTHead().insertRow();
  for (const label of headers) head.append(element('th', label));
  const body = view.createTBody();
  for (const row of rows) {
    const line = body.insertRow();
    for (const value of row) {
      const cell = line.insertCell();
      if (value instanceof Node) cell.append(value);
      else cell.textContent = value == null ? '—' : value;
    }
  }
  shell.append(view);
  return shell;
}
function base(definition) {
  return '/skills/' + encodeURIComponent(definition.id) + '/versions/' + definition.version;
}
async function mutate(path, method, body, message) {
  const result = await api(path, {method, body});
  await refresh();
  notice(message);
  return result;
}

function skillList(skills) {
  const wrapper = document.createDocumentFragment();
  const controls = element('div', null, 'controls');
  const filter = element('select');
  filter.setAttribute('aria-label', '状态筛选');
  for (const name of ['', 'CANDIDATE', 'DRAFT', 'ACTIVE', 'DISABLED']) {
    const option = element('option', statuses[name] || '全部状态');
    option.value = name;
    filter.append(option);
  }
  const result = element('div');
  function render() {
    const rows = skills.filter(item => !filter.value || filter.value === item.status).map(item => {
      const value = item.definition;
      const path = base(value);
      const actions = [button('详情', () => show('Skill 定义', element('pre', JSON.stringify(item, null, 2))))];
      actions.push(button('新版本', () => edit(item)));
      if (item.status === 'ACTIVE') {
        if (item.executable) actions.push(button('执行', () => runSkill(value)));
        if (item.executable && item.readOnly) {
          actions.push(button(item.autoEnabled ? '暂停自动' : '启用自动', () =>
            mutate(path + '/automatic', 'PUT', {enabled: !item.autoEnabled}, '自动触发设置已保存。')));
        }
        const link = element('a', '导出 ZIP', 'button');
        link.href = '/v1' + path + '/export';
        link.download = 'skill.zip';
        if (adminToken) link.addEventListener('click', async (event) => {
          event.preventDefault();
          try {
            const response = await fetch(link.href, {headers: {Authorization: 'Bearer ' + adminToken}});
            if (!response.ok) throw new Error('导出失败（' + response.status + '）');
            const url = URL.createObjectURL(await response.blob());
            const download = element('a');
            download.href = url;
            download.download = 'skill.zip';
            download.click();
            setTimeout(() => URL.revokeObjectURL(url), 1000);
          } catch (error) { notice(error.message, true); }
        });
        actions.push(link, button('停用', () => confirmAction('停用版本', '该版本将不可执行。',
          () => mutate(path + '/disable', 'POST', undefined, '版本已停用。'))));
      } else {
        actions.push(button('发布', () => confirmAction('确认发布版本',
          '发布后可按该版本已声明的能力和权限手动执行。',
          () => mutate(path + '/publish', 'POST', undefined, '版本已发布。')), 'primary'));
      }
      return [textWithSub(value.intent, value.id), 'v' + value.version, status(item.status),
        item.status === 'ACTIVE'
          ? textWithSub(item.executable ? (item.autoEnabled ? '自动触发已开启' : '手动执行') : '不可执行',
            item.blockedReason || (item.automaticFailures ? '自动失败 ' + item.automaticFailures + ' 次' : null))
          : '—', actionGroup(...actions)];
    });
    result.replaceChildren(table(['Skill', '版本', '发布状态', '执行状态', '操作'], rows,
      '暂无 Skill 版本', '导入 ZIP，或等待接入方上报成功流程。'));
  }
  controls.append(filter, element('span', '共 ' + skills.length + ' 个版本', 'sub'));
  filter.addEventListener('change', render);
  wrapper.append(controls, result);
  render();
  return wrapper;
}

function eventList(items) {
  const rows = items.map(item => [
    element('span', item.event.eventId, 'code'), item.event.origin, item.event.intent || '—', status(item.state),
    item.detail,
    item.event.outputValidated
      ? button('记录草稿', () => mutate('/skills/drafts', 'POST', {eventId: item.event.eventId}, '已记录草稿，请到 Skill 版本查看。'))
      : '—'
  ]);
  const section = document.createDocumentFragment();
  const controls = element('form', null, 'controls');
  const eventId = element('input');
  eventId.setAttribute('aria-label', '完成事件 ID');
  eventId.placeholder = '输入完成事件 ID';
  eventId.required = true;
  const record = element('button', '记录草稿', 'primary');
  controls.append(eventId, record);
  controls.addEventListener('submit', async (event) => {
    event.preventDefault();
    record.disabled = true;
    try {
      const registration = await api('/skills/drafts', {method: 'POST', body: {eventId: eventId.value.trim()}});
      notice(registration.state === 'PENDING' ? '已登记，成功事件到达后会自动生成草稿。' : '已记录草稿，请到 Skill 版本查看。');
    } catch (error) { notice(error.message, true); }
    finally { record.disabled = false; }
  });
  section.append(controls, table(['事件 ID', '来源', '意图', '状态', '处理结果', '操作'], rows,
    '暂无学习事件', '接入方完成运行后，事件会显示在这里。'));
  return section;
}

function runList(items) {
  const rows = items.map(run => {
    const actions = [button('详情', () => show('执行详情', element('pre', JSON.stringify(run, null, 2))))];
    if (run.approval) {
      actions.push(button('审批', () => show('审批实际操作', element('pre', JSON.stringify(run.approval, null, 2)),
        () => mutate('/skill-runs/' + run.id + '/approvals', 'POST', {digest: run.approval.digest, confirmed: true}, '审批已通过。'))));
      actions.push(button('拒绝', () => confirmAction('拒绝操作', run.approval.capability,
        () => mutate('/skill-runs/' + run.id + '/approvals', 'POST', {digest: run.approval.digest, confirmed: false}, '操作已拒绝。'))));
    }
    return [element('span', run.id, 'code'), textWithSub(run.skill.id, 'v' + run.skill.version),
      status(run.status), run.automatic ? '自动' : '手动', run.failure, actionGroup(...actions)];
  });
  return table(['执行 ID', 'Skill', '状态', '触发', '备注', '操作'], rows, '暂无执行记录', '从已发布的 Skill 发起一次执行。');
}

function matchForm() {
  const wrapper = document.createDocumentFragment();
  const form = element('form', null, 'surface form');
  const intent = element('input');
  intent.placeholder = '例如 text-normalization';
  intent.required = true;
  const input = element('textarea', '{\n  "text": "示例文本"\n}');
  const result = element('div', null, 'result');
  const launch = element('button', '计算匹配', 'primary');
  form.append(label('意图标识', intent), label('输入 JSON', input), launch);
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    launch.disabled = true;
    try {
      const matches = await api('/skills/match', {method: 'POST', body: {intent: intent.value.trim(), input: JSON.parse(input.value)}});
      result.replaceChildren(table(['Skill', '版本', '分数', '决策'], matches.map(item => [
        item.id, 'v' + item.version, item.score.toFixed(3), status(item.decision)
      ]), '暂无匹配', '输入结构或意图未达到匹配阈值。'));
    } catch (error) { notice(error.message, true); }
    finally { launch.disabled = false; }
  });
  wrapper.append(form, result);
  return wrapper;
}

function dataPage(inventory) {
  const section = document.createDocumentFragment();
  const controls = element('div', null, 'controls');
  controls.append(button('清空全部数据', () => confirmDeletion('all', '全部平台数据', []), 'danger'));
  if (inventory.pendingVectorDeletes) {
    controls.append(element('span', '待同步删除的索引记录 ' + inventory.pendingVectorDeletes, 'sub'));
  }
  const rows = inventory.categories.map(item => [item.label, item.count,
    item.related.join('、') || '—',
    button('删除此类数据', () => confirmDeletion(item.key, item.label, item.related), 'danger')]);
  section.append(controls, table(['数据类别', '记录数', '同时删除的类别', '操作'], rows, '暂无类别', ''));
  return section;
}

function confirmDeletion(key, name, related) {
  const message = ['永久删除「' + name + '」？'];
  if (related.length) message.push('同时删除' + related.join('、') + '。');
  if (key === 'all') message.push('平台签名密钥会保留。');
  show('确认删除', element('p', message.join(' ')), async () => {
    const result = await api('/data-admin/' + encodeURIComponent(key), {method: 'DELETE'});
    await refresh();
    const suffix = result.pendingVectorDeletes ? ' 待同步删除 ' + result.pendingVectorDeletes + ' 条索引记录。' : '';
    notice('删除完成，共移除 ' + result.deletedRows + ' 条存储记录。' + suffix);
  }, '永久删除');
}

function label(name, input) {
  const field = element('label', name);
  field.append(input);
  return field;
}
function edit(item) {
  const input = element('textarea', JSON.stringify(item.definition, null, 2));
  show('创建新版本', label('流程定义 JSON', input), () =>
    mutate(base(item.definition) + '/revise', 'POST', JSON.parse(input.value), '新版本草稿已创建。'));
}
function runSkill(definition) {
  const example = {};
  for (const [field, spec] of Object.entries(definition.inputSchema.properties)) {
    const defaults = {string: '', integer: 0, number: 0, boolean: false, array: [], object: {}, null: null};
    if (definition.inputSchema.required.includes(field)) example[field] = defaults[spec.type];
  }
  const input = element('textarea', JSON.stringify(example, null, 2));
  show('执行 Skill', label('输入 JSON', input), async () => {
    const run = await api('/skill-runs', {method: 'POST', body: {id: definition.id, version: definition.version,
      requestId: crypto.randomUUID(), automatic: false, input: JSON.parse(input.value)}});
    location.hash = '#runs';
    notice('运行已入队 ' + run.id);
  });
}
function confirmAction(title, message, action) { show(title, element('p', message), action); }
function show(title, body, action, submitLabel = '确认') {
  const dialog = select('#dialog');
  const submit = select('#submit');
  select('#dialog-title').textContent = title;
  select('#dialog-content').replaceChildren(body);
  select('#dialog-error').hidden = true;
  submit.hidden = !action;
  submit.textContent = submitLabel;
  submit.className = submitLabel === '永久删除' ? 'danger' : 'primary';
  select('#dialog-form').onsubmit = async (event) => {
    event.preventDefault();
    if (!action) return;
    submit.disabled = true;
    try { await action(); dialog.close(); }
    catch (error) {
      const message = select('#dialog-error');
      message.textContent = error.message;
      message.hidden = false;
    } finally { submit.disabled = false; }
  };
  if (!dialog.open) dialog.showModal();
}

async function refresh() {
  const turn = ++generation;
  const page = Object.hasOwn(pages, location.hash.slice(1)) ? location.hash.slice(1) : 'skills';
  for (const item of document.querySelectorAll('nav a')) {
    if (item.dataset.page === page) item.setAttribute('aria-current', 'page');
    else item.removeAttribute('aria-current');
  }
  select('#page-title').textContent = pages[page][0];
  select('#page-description').textContent = pages[page][1];
  try {
    let content;
    if (page === 'skills') content = skillList(await api('/skills'));
    if (page === 'events') content = eventList(await api('/events'));
    if (page === 'memory') content = await memoryPage();
    if (page === 'runs') content = runList(await api('/skill-runs'));
    if (page === 'match') content = matchForm();
    if (page === 'data') content = dataPage(await api('/data-admin'));
    if (turn === generation) {
      select('#content').replaceChildren(content);
      select('#connection').textContent = '本地服务已连接';
      if (select('#notice').hasAttribute('data-error')) notice('');
    }
  } catch (error) {
    if (turn === generation) {
      select('#content').replaceChildren();
      select('#connection').textContent = '连接失败';
      notice(error.message, true);
    }
  }
}
select('#close').addEventListener('click', () => select('#dialog').close());
select('#refresh').addEventListener('click', refresh);
select('#authorization').addEventListener('click', () => {
  const input = element('input');
  input.type = 'password';
  input.autocomplete = 'off';
  input.setAttribute('aria-label', '管理令牌');
  show('管理令牌', input, async () => {
    adminToken = input.value.trim();
    await refresh();
  });
});
select('#zip').addEventListener('change', async (event) => {
  const file = event.target.files[0];
  if (!file) return;
  const form = new FormData();
  form.append('file', file);
  try { await mutate('/skill-imports', 'POST', form, '导入完成，新版本可在管理台审核发布。'); }
  catch (error) { notice(error.message, true); }
  finally { event.target.value = ''; }
});
window.addEventListener('hashchange', refresh);
refresh();
