'use strict';

const sceneExample = '仅用于前端页面设计。未点名时项目名须以 mc 开头，忽略大小写。用户本轮明确要求使用该 Skill 时只豁免项目前缀检查。用户明确禁止时跳过。';
const gitStates = {DRAFT:'可导入', RENAME:'需改名', CHOOSE_SOURCE:'同名待选', TEMPLATE:'模板',
  INVALID:'不可导入', UPDATE:'已有关联', OCCUPIED:'ID 已占用'};

function scenarioField(container, value) {
  const input = field(container, '使用场景', 'textarea');
  input.value = value || '';
  input.placeholder = '例如，' + sceneExample;
  input.maxLength = 2000;
  input.required = false;
  return input;
}

function scenarioEditor(body, version, path, reviewKey, readOnly = false) {
  const {skill, git} = version;
  const scenario = readOnly ? null : scenarioField(body, skill.usageScenario);
  if (scenario) {
    scenario.readOnly = !['DRAFT','PUBLISHED'].includes(version.status);
    body.append(element('p','Agent 在读取正文前自行判断场景。请写明任务、点名例外、禁止条件和信息不全时的处理方式。','sub'));
  }
  if (scenario && !scenario.readOnly) {
    const error = element('p', '', 'inline-error');
    body.append(button(version.status === 'DRAFT' ? '保存场景并重新审核' : '以此场景新建草稿', async () => {
      try {
        const updated = await api(path + '/scenario', {method:'POST', body:{reviewKey,usageScenario:scenario.value.trim()}});
        await refresh();
        await openSkillReview(updated.skill);
      } catch (e) { error.textContent = e.message; }
    }),error);
  }
  if (git) {
    body.append(element('h3','Git 来源'), memoryFacts([['仓库',git.url],['分支',git.branch],
      ['提交',git.commit],['入口',git.path],['文件对象',git.blob],['原名',git.originalName],
      ['发布基线',version.baseline ? 'v'+version.baseline : '首版'],['声明依赖',git.dependencies || '未声明'],
      ['目录内其他文件',String(git.otherFiles)]]));
    if (version.status === 'PUBLISHED') body.append(button('检查上游更新',()=>{
      syncSource = git;
      select('#dialog').close();
      location.hash = 'git';
    }));
    if (version.baseline) {
      const diff = element('details');
      const result = element('div',null,'memory-details');
      diff.append(element('summary','对照上个发布版本'),result);
      diff.ontoggle = async () => {
        if (!diff.open || result.childElementCount) return;
        try {
          const previous = (await api('/skill-admin/versions/'+skill.id+'/'+version.baseline+'/review')).version;
          const before = previous.skill.content.split('\n'), after = skill.content.split('\n');
          let left=0, right=0;
          while (left < Math.min(before.length,after.length) && before[left] === after[left]) left++;
          while (right < Math.min(before.length,after.length)-left && before[before.length-1-right] === after[after.length-1-right]) right++;
          result.append(memoryFacts([['原提交', previous.git?.commit],['原场景',previous.skill.usageScenario],['原依赖',previous.git?.dependencies || '无'],
            ['原附件',previous.git?.files.map(f=>f.path+' · '+f.sha256.slice(0,12)).join('，') || '无']]));
          if (left === before.length && left === after.length) result.append(element('p','入口正文无变化'));
          else result.append(element('h3','原文 · 从第 '+(left+1)+' 行起'),element('pre',before.slice(left,before.length-right).join('\n')),
            element('h3','新稿 · 从第 '+(left+1)+' 行起'),element('pre',after.slice(left,after.length-right).join('\n')));
        } catch(e) { result.textContent=e.message; }
      };
      body.append(diff);
    }
    body.append(element('h3','附件与依赖'),element('p','必要文件 · '+(git.required.join('，') || '未声明'),'sub'));
    for (const file of git.files) {
      const panel = element('details');
      panel.append(element('summary',file.path+' · '+file.bytes+' B · '+file.sha256.slice(0,12)));
      panel.ontoggle = async () => {
        if (!panel.open || panel.childElementCount>1) return;
        try {
          const data = await api(path+'/asset?path='+encodeURIComponent(file.path));
          panel.append(element('pre',data.text));
        } catch(e) { panel.append(element('p',e.message,'inline-error')); }
      };
      body.append(panel);
    }
  }
  if (version.status === 'PUBLISHED') {
    body.append(button('撤销此版本',()=>{
      const panel = element('div',null,'memory-details');
      panel.append(element('p','立即停止发放此版本和附件。其余已发布版本中版本号最高的继续生效，若无则下架。'));
      const reviewer=field(panel,'审核人'), reason=field(panel,'撤销原因');
      show('确认撤销 '+skill.title+' v'+skill.version,panel,async()=>{
        await api(path+'/revoke',{method:'POST',body:{confirmed:true,reviewKey,reviewer:reviewer.value.trim(),reason:reason.value.trim()}});
        await refresh();
        notice('已撤销该版本。');
      },'确认撤销');
    },'danger'));
  }
  return scenario;
}

let syncSource;
function gitPage() {
  const page = element('div',null,'git-page');
  const updating = syncSource;
  const source = element('form',null,'surface git-source');
  const url = field(source,'仓库链接');
  url.type = 'url';
  url.placeholder = 'https://github.com/anbeime/skill.git';
  const branch = field(source,'分支');
  branch.value = 'main';
  const dir = field(source,'子目录（可选）');
  dir.required = false;
  dir.placeholder = '全部目录';
  const scan = element('button','扫描仓库','primary');
  const results = element('div',null,'git-results');
  source.append(scan);
  const hint = element('p','仅扫描受信任的 HTTPS 仓库。不会执行脚本或展开子模块，请勿在链接中填写凭据。','sub');
  source.onsubmit = async event => {
    event.preventDefault();
    results.replaceChildren();
    notice('');
    scan.disabled = true;
    scan.textContent = '扫描中…';
    try {
      const data = await api('/skill-admin/git/scan', {method:'POST',
        body:{url:url.value.trim(),branch:branch.value.trim(),directory:dir.value.trim()}});
      const target = updating && data.url === updating.url ? updating.path : null;
      results.replaceChildren(gitResults(data,target,(await api(scenePath)).draft.tree));
      if (target && !data.candidates.some(c=>c.path===target))
        notice('仓库中未找到原入口，请核对分支与子目录。已清空默认选择。',true);
    } catch (e) { notice(e.message,true); }
    finally { scan.disabled = false; scan.textContent = '扫描仓库'; }
  };
  if (syncSource) {
    url.value = syncSource.url;
    branch.value = syncSource.branch;
    dir.value = syncSource.path.split('/').slice(0,-1).join('/');
    syncSource = null;
    hint.textContent = '扫描上游后选择原入口。新稿继承现有场景，发布前可对照两个版本。';
  }
  page.append(source,hint,results);
  return page;
}

function gitResults(scan, target, tree) {
  const placement=element('div',null,'surface git-batch scene-options');
  const mode=field(placement,'新增 Skill 发布位置','select');
  mode.add(new Option('独立 Skill（默认）','root'));
  mode.add(new Option('仅通过场景组','group'));
  const picker=element('div',null,'picker');
  const destinations=tree.groups.map(g=>[g.id,sceneToggle(picker,sceneTrail(tree,g.id).map(n=>n.name).join(' / '))]);
  if(!destinations.length)picker.append(element('p','请先在场景管理中新建场景组。'));
  mode.onchange=()=>{picker.hidden=mode.value!=='group'};
  mode.onchange();
  placement.append(picker,element('span','同步保留原位置。仅组内新稿审核后，请在场景管理中加入目录草稿并发布。','sub'));
  const defaultSelection = item => !item.error && (target ? target === item.path && item.disposition === 'UPDATE' : item.disposition === 'DRAFT');
  const section = element('div',null,'git-list');
  const batch = element('details',null,'surface git-batch');
  batch.append(element('summary','批量填写使用场景'));
  const shared = scenarioField(batch,'');
  const controls = element('div',null,'controls');
  const search = element('input');
  search.type = 'search';
  search.placeholder = '按名称或路径查找';
  search.setAttribute('aria-label',search.placeholder);
  const count = element('strong');
  const pendingOnly = element('input');
  pendingOnly.type = 'checkbox';
  const pending = item => !['DRAFT','UPDATE'].includes(item.disposition);
  const pendingLabel = element('label',null,'asset-choice');
  pendingLabel.append(pendingOnly,document.createTextNode('仅待处理 '+scan.candidates.filter(pending).length+' 项'));
  const all = scan.candidates.map(item => {
    const check = element('input');
    check.type = 'checkbox';
    check.setAttribute('aria-label', '选择 ' + item.path);
    check.checked = defaultSelection(item);
    check.disabled = !!item.error;
    const id = element('input');
    id.value = item.id;
    id.setAttribute('aria-label', '平台 ID ' + item.path);
    id.disabled = !!item.error;
    const panel = element('details',null,'git-item');
    panel.append(element('summary',item.name || '无有效名称'),element('p',item.path,'code'));
    const scene = scenarioField(panel,item.usageScenario || (item.disposition === 'UPDATE' ? '' : item.suggestion));
    let customized = false;
    scene.readOnly = item.disposition === 'UPDATE';
    if (scene.readOnly) panel.append(element('p','同步继承管理员场景，变更请在审核页保存。','sub'));
    else if (item.suggestion) panel.append(button('恢复上游建议',()=>{
      scene.value = item.suggestion;
      customized = false;
      update();
    }));
    panel.append(element('p',item.description),element('p','声明依赖 · '+(item.dependencies || '未声明'),'sub'));
    const files = [];
    let required;
    if (item.previousCommit) panel.append(element('p','上次提交 '+item.previousCommit+' · '+item.change,'code'));
    if (item.available?.length || item.required?.length || item.references?.length || item.otherFiles) {
      const manifest = element('details');
      const summary = element('summary');
      const selectionInfo = element('p','','sub');
      function recount() {
        const n = files.filter(f=>f.pick.checked).length;
        summary.textContent = '附件清单 · 已选 '+n+' / '+files.length;
        const chosen = new Set(files.filter(f=>f.pick.checked).map(f=>f.name));
        const missing = required.value.split('\n').map(v=>v.trim()).filter(v=>v && !chosen.has(v));
        selectionInfo.textContent = missing.length ? '必要附件未选或不可用，仍可保存草稿 · '+missing.join('、') : '';
        selectionInfo.className = missing.length ? 'inline-error' : 'sub';
      }
      manifest.append(summary,element('p','默认选择全部可用文本附件。单文件小于 64 KiB，每个 Skill 合计最多 12 MiB。发布前请核对分发范围。','sub'));
      required = field(manifest,'必要附件相对路径（每行一个）','textarea');
      required.required=false;
      required.value=(item.required||[]).join('\n');
      required.oninput = recount;
      manifest.append(element('p','上游 required_files 声明的文件必须保留。正文链接仅供参考，确认必需后再加入清单。','sub'));
      if (item.references?.length) {
        const refs = element('details');
        refs.append(element('summary','正文引用建议 · '+item.references.length+' 项'));
        const available = new Set(item.available);
        for (const name of item.references) {
          const line = element('div',null,'actions');
          line.append(element('span',name,'code'));
          if (available.has(name)) line.append(button('标为必要',()=>{
            const paths = new Set(required.value.split('\n').map(v=>v.trim()).filter(Boolean));
            paths.add(name);
            required.value = [...paths].join('\n');
            recount();
          }));
          else line.append(element('span','当前不可用','sub'));
          refs.append(line);
        }
        manifest.append(refs);
      }
      manifest.append(selectionInfo);
      const selectFiles = value => {for(const f of files) f.pick.checked = value; recount();};
      if (item.available?.length) manifest.append(button('全选附件',()=>selectFiles(true)),button('清空附件',()=>selectFiles(false)));
      for (const name of item.available || []) {
        const label=element('label',null,'asset-choice');
        const pick=element('input');
        pick.type='checkbox';
        pick.checked=true;
        pick.onchange=recount;
        label.append(pick,document.createTextNode(name));
        files.push({name,pick});
        manifest.append(label);
      }
      recount();
      panel.append(manifest);
    }
    const title = element('div',null,'git-title');
    title.append(panel,element('span',item.path,'sub'));
    const tag = element('span');
    const fields = [check,title,id,textWithSub(gitStates[item.disposition],item.error || '其他文件 '+item.otherFiles),tag];
    const issue = element('p','','inline-error');
    title.append(issue);
    check.onchange = update;
    scene.oninput = ()=>{customized = true; update();};
    tag.append(button('填写场景',()=>{panel.open = !panel.open; if(panel.open) scene.focus();}));
    return {item,check,id,scene,fields,tag,files,required,issue,isCustomized:()=>customized};
  });
  function update() {
    const chosen = all.filter(r=>r.check.checked);
    count.textContent = '已选 ' + chosen.length + ' / ' + all.length + ' · 待填场景 ' + chosen.filter(r=>!r.scene.value.trim()).length;
    for (const r of all) r.tag.firstChild.textContent = r.scene.value.trim() ? '查看场景' : '填写场景';
  }
  const list = element('div');
  function filter() {
    const term = search.value.trim().toLowerCase();
    const rows = all.filter(r=>(!pendingOnly.checked || pending(r.item) || r.issue.textContent) &&
      (r.item.name+' '+r.item.path+' '+r.id.value).toLowerCase().includes(term)).sort((a,b)=>Number(!!b.issue.textContent)-Number(!!a.issue.textContent)).map(r=>r.fields);
    list.replaceChildren(table(['选择','名称与入口','平台 ID','状态','使用场景'], rows,'没有匹配入口','请检查搜索条件或仓库子目录。'));
  }
  search.oninput = pendingOnly.onchange = filter;
  batch.append(button('替换已选项的上游建议和空白场景',()=>{
    if (!shared.value.trim()) throw new Error('请先填写批量场景');
    for (const r of all) if (r.check.checked && !r.scene.readOnly && (!r.isCustomized() || !r.scene.value.trim())) r.scene.value = shared.value.trim();
    update();
  }));
  const submit = button('导入为草稿', async ()=>{
    const selections = all.filter(r=>r.check.checked).map(r=>({path:r.item.path,id:r.id.value.trim(),usageScenario:r.scene.value.trim(),
      files:r.files.filter(f=>f.pick.checked).map(f=>f.name),required:(r.required?.value || '').split('\n').map(p=>p.trim()).filter(Boolean)}));
    if (!selections.length) throw new Error('请至少选择一个入口');
    const groupIds=mode.value==='group'?destinations.filter(([,check])=>check.checked).map(([id])=>id):[];
    if(mode.value==='group'&&!groupIds.length)throw new Error('请选择目标场景组');
    let result;
    try {
      result = await api('/skill-admin/git/import',{method:'POST',body:{scanId:scan.scanId,selections,groupIds}});
    } catch (e) {
      if (!e.failures?.length) throw e;
      result = {created:0,unchanged:0,failures:e.failures};
    }
    const summary = '新增 '+result.created+' 份草稿，跳过 '+result.unchanged+' 份未变化的版本。';
    if (result.failures?.length) {
      const failed = new Map(result.failures.map(f=>[f.path,f]));
      for (const row of all) {
        const failure = failed.get(row.item.path);
        row.check.checked = Boolean(failure);
        row.issue.textContent = failure ? failure.id+' · '+failure.path+' · '+failure.reason : '';
      }
      search.value = '';
      pendingOnly.checked = false;
      update();
      filter();
      const first = result.failures[0];
      notice(summary+failed.size+' 项失败，已仅勾选失败项。请修改后重试。首项 '+first.id+' · '+first.path+' · '+first.reason,true);
      return;
    }
    notice(summary+'请逐项审核后发布。');
    location.hash = 'skills';
  },'primary');
  controls.append(count,pendingLabel,search,button('恢复默认选择',()=>{
    for(const r of all) r.check.checked = defaultSelection(r.item);
    update();
  }),button('清空选择',()=>{for(const r of all) r.check.checked = false; update();}),submit);
  section.append(element('p',scan.url+' · '+scan.branch+' · '+scan.commit+' · 跳过不安全路径 '+scan.skippedPaths,'code'),placement,batch,
    element('p','搜索和筛选保留已勾选项。新场景默认采用上游建议，附件默认全选。请在发布前核对。','sub'),controls,list);
  filter();
  update();
  return section;
}
