// 管理员在同一入口查看归纳草稿与已发布 Skill。
'use strict';

const pages = {
  skills: ['Skill 版本', '管理 Git 导入和归纳草稿，编辑使用场景并审核发布。'],
  scenes: ['场景管理', '独立 Skill 直接获取。加入组后，Agent 通过每层使用场景才会读取正文。'],
  git: ['从 Git 导入', '新 Skill 默认使用上游建议，附件默认全选。导入只生成待审核草稿。'],
  overview: ['数据概览', '按轨迹统计收件和验收情况，按业务根标识估算独立任务数。'],
  'platform-calls': ['调用平台统计', '统计外部 Agent 到达平台的业务请求。'],
  'external-model-calls': ['平台调用外部模型统计', '统计平台实际发出的模型请求尝试。'],
  memory: ['采集记录', '查看任务描述、宿主轨迹和决策依据。']
};
const statuses = {DRAFT: '待发布确认', PUBLISHED: '已发布', REJECTED: '已驳回', REVOKED: '已撤销'};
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
// 统一处理鉴权头和接口错误。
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
    const error = new Error(details.message || details.error || '请求失败（' + response.status + '）');
    error.status = response.status;
    error.failures = details.failures;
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
  for (const label of headers) {
    const cell = element('th');
    cell.append(label);
    head.append(cell);
  }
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

function draftCheckbox(label) {
  const box = element('input');
  box.type = 'checkbox';
  box.setAttribute('aria-label', label);
  return box;
}

function skillList(versions, selectedDrafts, directory) {
  const container = element('div');
  const controls = element('div', null, 'controls');
  controls.append(button('从 Git 导入', () => { location.hash = 'git'; }, 'primary'));
  controls.append(button('归纳待处理上报', async () => {
    notice('正在按任务类型归纳。');
    const result = await api('/skill-admin/batches', {method: 'POST'});
    await refresh();
    notice('本批读取 ' + result.sourceCount + ' 条轨迹，生成 ' + result.drafts.length + ' 份待确认 Skill，' + result.unassigned.length + ' 条未提炼。');
  }));
  const chosen = new Map();
  const latest = scenePublished(versions);
  for (const {skill} of latest.values()) if (skill.usageScenario?.trim()) chosen.set(skill, draftCheckbox('编组 '+skill.id));
  if (chosen.size) controls.append(button('批量编组', () => {
    const items = [...chosen.keys()].filter(s=>chosen.get(s).checked);
    if (!items.length) throw new Error('请先勾选已发布的 Skill');
    editMembership(directory.draft, items, () => refresh());
  }));
  const drafts = new Map();
  const all = draftCheckbox('全选待审核草稿');
  const rows = versions.map(({skill, git, status: state}) => {
    if (state === 'DRAFT') {
      const box = draftCheckbox('选择 ' + skill.title + ' v' + skill.version);
      box.checked = selectedDrafts?.has(reviewPath(skill)) || false;
      box.onchange = updateSelection;
      drafts.set(skill, box);
    }
    return [
      drafts.get(skill) || chosen.get(skill) || '',
      textWithSub(skill.title, skill.taskType), git ? 'Git' : '归纳',
      element('span', skill.usageScenario || (state === 'DRAFT' ? '待填写' : '缺少场景 · 暂停分发'), 'scenario-summary'),
      'v' + skill.version, status(state), directory.pending?.some(p=>p.id===skill.id&&p.version===skill.version)?'待入组':
        state==='PUBLISHED'&&!skill.usageScenario?.trim()?'暂停分发':sceneLocation(directory.active.tree,skill.id),
      button(state === 'DRAFT' ? '审核草稿' : '查看详情', () => openSkillReview(skill))
    ];
  });
  const selected = () => [...drafts.keys()].filter(skill => drafts.get(skill).checked);
  const count = element('span', '', 'selection-count');
  count.setAttribute('aria-live', 'polite');
  const publish = button('批量发布', () => openBatchReview(selected(), 'publish'), 'primary');
  const reject = button('批量驳回', () => openBatchReview(selected(), 'reject'), 'danger');
  function updateSelection() {
    const n = selected().length;
    count.textContent = '已选 ' + n + ' / ' + drafts.size + ' 份草稿';
    all.checked = n === drafts.size;
    all.indeterminate = n > 0 && n < drafts.size;
    publish.disabled = reject.disabled = !n;
  }
  all.onchange = () => {
    for (const box of drafts.values()) box.checked = all.checked;
    updateSelection();
  };
  if (drafts.size) {
    controls.append(count, publish, reject);
    updateSelection();
  }
  container.className = 'skill-list';
  container.append(controls, table([drafts.size ? all : '', 'Skill', '来源', '使用场景', '版本', '状态', '发布位置', '操作'], rows, '暂无 Skill', '上报材料归纳完成后，草稿会显示在这里。'));
  return container;
}

function show(title, body, action, submitLabel = '确认') {
  const dialog = select('#dialog');
  const submit = select('#submit');
  select('#dialog-title').textContent = title;
  select('#dialog-content').replaceChildren(body);
  select('#dialog-error').hidden = true;
  submit.hidden = !action;
  submit.textContent = submitLabel;
  submit.className = 'primary';
  select('#dialog-form').onsubmit = async (event) => {
    event.preventDefault();
    if (!action || submit.disabled) return;
    submit.disabled = true;
    select('#close').disabled = true;
    dialog.oncancel = event => event.preventDefault();
    try { await action(); dialog.close(); }
    catch (error) {
      const message = select('#dialog-error');
      message.textContent = error.message;
      message.hidden = false;
    } finally {
      submit.disabled = false;
      select('#close').disabled = false;
      dialog.oncancel = null;
    }
  };
  if (!dialog.open) dialog.showModal();
}


async function refresh({selectedDrafts} = {}) {
  const turn = ++generation;
  const page = Object.hasOwn(pages, location.hash.slice(1)) ? location.hash.slice(1) : 'skills';
  for (const item of document.querySelectorAll('nav a')) {
    if (item.dataset.page === page) item.setAttribute('aria-current', 'page');
    else item.removeAttribute('aria-current');
  }
  select('#page-title').textContent = pages[page][0];
  select('#page-description').textContent = pages[page][1];
  try {
    const content = page === 'scenes' ? await scenePage() : page === 'git' ? gitPage() : page === 'skills' ? skillList(await api('/skill-admin/versions'), selectedDrafts, await api(scenePath)) : page === 'overview' ? await overviewPage() : page === 'platform-calls' ? await statisticsPage('platform-calls') : page === 'external-model-calls' ? await statisticsPage('external-model-calls') : await memoryPage();
    if (turn !== generation) return;
    select('#content').replaceChildren(content);
    select('#connection').textContent = '本地服务已连接';
    if (select('#notice').hasAttribute('data-error')) notice('');
  } catch (error) {
    if (turn !== generation) return;
    select('#content').replaceChildren();
    select('#connection').textContent = error.status === 403 ? '等待管理令牌' : '请求失败';
    notice(error.status === 403 ? '请设置管理令牌以查看草稿和上报记录。' : error.message, true);
  }
}

async function statisticsPage(kind) {
  const data = await api('/skill-admin/statistics/' + kind);
  const rows = [['请求总数', data.total]];
  for (const [key, value] of Object.entries(data.byOutcome || {})) rows.push([key, value]);
  return table(['指标', '数值'], rows, '暂无统计', '采集到的请求会显示在这里。');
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
window.addEventListener('hashchange', refresh);
refresh();
