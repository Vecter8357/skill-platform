// 管理员在同一入口查看归纳草稿与已发布 Skill。
'use strict';

const pages = {
  skills: ['Skill 版本', '查看归纳结果并确认发布。'],
  memory: ['采集记录', '查看任务描述、宿主轨迹和决策依据。']
};
const statuses = {DRAFT: '待发布确认', PUBLISHED: '已发布'};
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

function skillList(versions) {
  const container = element('div');
  const controls = element('div', null, 'controls');
  controls.append(button('归纳待处理上报', async () => {
    notice('正在按任务类型归纳。');
    const result = await api('/skill-admin/batches', {method: 'POST'});
    await refresh();
    notice('本批读取 ' + result.sourceCount + ' 条轨迹，生成 ' + result.drafts.length + ' 份待确认 Skill。');
  }, 'primary'));
  const rows = versions.map(({skill, status: state, sources}) => {
    const actions = [button('查看 Skill', () => {
      const document = element('div');
      document.append(element('pre', skill.content));
      if (sources.length) document.append(element('p', '来源轨迹 ' + sources.map(source => source.traceId).join('、'), 'code'));
      show(skill.title, document);
    })];
    if (state === 'DRAFT') actions.push(button('发布', () => {
      show('确认发布', element('p', '发布 ' + skill.title + ' v' + skill.version + ' 后，其他 Agent 可以读取。'), async () => {
        const path = '/skill-admin/versions/' + encodeURIComponent(skill.id) + '/' + skill.version + '/publish';
        await api(path, {method: 'POST', body: {confirmed: true}});
        await refresh();
        notice('已发布 ' + skill.title + ' v' + skill.version + '。');
      }, '确认发布');
    }));
    return [textWithSub(skill.title, skill.taskType), 'v' + skill.version, status(state), actionGroup(...actions)];
  });
  container.append(controls, table(['Skill', '版本', '状态', '操作'], rows, '暂无 Skill', '上报材料归纳完成后，草稿会显示在这里。'));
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
    const content = page === 'skills' ? skillList(await api('/skill-admin/versions')) : await memoryPage();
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
