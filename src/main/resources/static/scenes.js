'use strict';
const scenePath='/skill-admin/scenes';
function scenePublished(versions) {
  const latest=new Map();
  for(const item of versions) if(item.status==='PUBLISHED' && (latest.get(item.skill.id)?.skill.version||0)<item.skill.version)
    latest.set(item.skill.id,item);
  return latest;
}
function sceneTrail(tree,id) {
  const path=[];
  for(let g=tree.groups.find(g=>g.id===id);g;g=tree.groups.find(p=>p.id===g.parent)) path.unshift(g);
  return path;
}
function sceneLocation(tree,id) {
  const p=tree.placements.find(p=>p.id===id);
  if(!p) return '独立';
  return p.groups.map(k=>sceneTrail(tree,k).map(g=>g.name+(g.enabled?'':'（停用）')).join(' / ')).join('、')||'暂停分发';
}
function sceneToggle(box,label,on=false) {
  const row=element('label'),check=draftCheckbox(label);
  check.checked=on;
  row.append(check,element('span',label));
  box.append(row);
  return check;
}
function sceneSelect(box,label,groups,initial='',empty='根目录') {
  const input=field(box,label,'select');
  input.required=false;
  if(empty) input.add(new Option(empty,''));
  for(const g of groups) input.add(new Option(g.name+' · '+g.id,g.id));
  if(initial) input.value=initial;
  return input;
}
function saveScenes(work,tree) {
  return api(scenePath+'/save',{method:'POST',body:{key:work.key,tree}});
}
function setPlacement(tree,skill,groups) {
  tree.placements=tree.placements.filter(p=>p.id!==skill.id);
  if(groups!==null)tree.placements.push({id:skill.id,version:skill.version,groups});
}
function editMembership(work,items,done) {
  const tree=work.tree, box=element('div',null,'scene-options');
  box.append(element('p',items.map(s=>s.id+' v'+s.version).join('、')));
  const mode=sceneSelect(box,'发布位置',[{id:'add',name:'追加到组'},{id:'set',name:'移动到指定组'},
    {id:'root',name:'独立发布'},{id:'pause',name:'暂停分发'}],'add',null);
  const choices=tree.groups.map(g=>[g.id,sceneToggle(box,g.name+' · '+g.id)]);
  const create=field(box,'或新建顶层组 ID（小写英文、数字、短横线）');
  create.required=false;
  const name=field(box,'新组名称'),scene=field(box,'新组使用场景','textarea');
  name.required=scene.required=false;
  mode.onchange=()=>{for(const f of [...choices.map(x=>x[1]),create,name,scene])
    f.parentElement.hidden=['root','pause'].includes(mode.value)};
  box.append(element('p','保存后请到「场景管理」审核发布。版本调整会影响引用它的所有组。','sub'));
  show('设置发布位置',box,async()=>{
    const next=structuredClone(tree);
    const target=choices.filter(x=>x[1].checked).map(x=>x[0]);
    if(!['root','pause'].includes(mode.value)){
      if(create.value.trim()){
        const id=create.value.trim();
        next.groups.push({id,parent:'',name:name.value.trim(),usageScenario:scene.value.trim(),description:'',prefix:'',ignoreCase:true,allowNamedPrefixException:false,enabled:true});
        target.push(id);
      }
      if(!target.length)throw new Error('请选择或新建场景组');
    }
    for(const s of items){
      const old=next.placements.find(p=>p.id===s.id)?.groups||[];
      setPlacement(next,s,mode.value==='root'?null:mode.value==='pause'?[]:mode.value==='add'?[...new Set([...old,...target])]:target);
    }
    await saveScenes(work,next);
    await done();
    notice('已保存目录草稿，请在场景管理中核对并发布。');
  },'保存草稿');
}
let sceneFocus='';
async function scenePage() {
  const [{active,draft,pending=[]},versions]=await Promise.all([api(scenePath),api('/skill-admin/versions')]);
  const tree=draft.tree,latest=scenePublished(versions);
  const main=element('div'),toolbar=element('div',null,'controls'),grid=element('div',null,'scene-layout');
  const nav=element('div',null,'scene-tree surface'),body=element('div',null,'scene-body surface');
  main.append(toolbar);
  const queue=pending.filter(p=>versions.some(v=>v.skill.id===p.id&&v.skill.version===p.version&&['PUBLISHED','DRAFT'].includes(v.status)));
  if(queue.length){
    const box=element('details',null,'surface scene-body');
    box.append(element('summary','Git 待入组 · '+queue.length+' 项（目录发布前暂停分发）'));
    const rows=[],ready=[];
    for(const p of queue){
      const staged=tree.placements.some(x=>x.id===p.id&&x.version===p.version&&x.groups.length);
      const approved=latest.get(p.id)?.skill.version===p.version;
      const valid=p.groups.every(id=>tree.groups.some(g=>g.id===id));
      if(!staged&&approved&&valid)ready.push(p);
      rows.push([p.id+' v'+p.version,p.groups.join('、'),!approved?'待审核 Skill':staged?'已入草稿':valid?'可加入':'请手动选择目标组']);
    }
    if(ready.length)box.append(button('加入已审核的 '+ready.length+' 项',async()=>{
      const next=structuredClone(tree);
      for(const item of ready)setPlacement(next,item,item.groups);
      await save(next);
    },'primary'));
    box.append(table(['Skill','目标组','进度'],rows));
    main.append(box);
  }
  main.append(grid); grid.append(nav,body);
  const find=id=>tree.groups.find(g=>g.id===id);
  if(!find(sceneFocus)) sceneFocus='';
  async function save(next,focus=sceneFocus) {
    await saveScenes(draft,next);
    sceneFocus=focus;
    await refresh();
    notice('已保存草稿，发布后生效。');
  }
  function editor(old,copy=false) {
    const box=element('div',null,'scene-options');
    function text(label,value='',required=true,tag='input') {
      const el=field(box,label,tag);
      el.value=value;el.required=required;return el;
    }
    const id=text('组 ID（小写英文、数字、短横线）',copy?'':old?.id);
    id.readOnly=!!old&&!copy;
    const name=text('组名称',old?.name);
    const parent=sceneSelect(box,'上级位置',tree.groups.filter(g=>copy||!old||!sceneTrail(tree,g.id).includes(old)),old?.parent??sceneFocus);
    const description=text('一句话用途',old?.description,false);
    const usage=text('使用场景及排除条件',old?.usageScenario,true,'textarea');
    const prefix=text('项目前缀（留空不限）',old?.prefix,false);
    const ignore=sceneToggle(box,'忽略前缀大小写',old?.ignoreCase??true);
    const named=sceneToggle(box,'仅明确点名的成员可豁免本层项目前缀',old?.allowNamedPrefixException);
    const enabled=sceneToggle(box,'启用该组',old?.enabled??true);
    if(copy)box.append(element('small','复制共享条件与直属 Skill，子组保持原有位置。'));
    show(copy?'复制场景组':old?'编辑场景组':'新建场景组',box,async()=>{
      const key=id.value.trim(),next=structuredClone(tree);
      if((copy||!old)&&find(key))throw new Error('组 ID 重复');
      const value={id:key,name:name.value.trim(),parent:parent.value,description:description.value.trim(),
        usageScenario:usage.value.trim(),prefix:prefix.value.trim(),ignoreCase:ignore.checked,
        allowNamedPrefixException:named.checked,enabled:enabled.checked};
      if(old&&!copy)next.groups[next.groups.findIndex(g=>g.id===key)]=value;
      else next.groups.push(value);
      if(copy)for(const p of next.placements)if(p.groups.includes(old.id))p.groups.push(key);
      await save(next,key);
    },'保存草稿');
  }
  function add(group){
    const box=element('div',null,'scene-options');
    const query=field(box,'按名称、ID、Git 仓库或路径查找');query.required=false;
    const all=sceneToggle(box,'全选当前结果');
    const list=element('div',null,'picker');box.append(list);
    const picks=[];
    for(const {skill:s,git} of latest.values()){
      const placement=tree.placements.find(p=>p.id===s.id);
      if(placement?.groups.includes(group.id)||!s.usageScenario?.trim())continue;
      const label=s.id+' v'+(placement?.version||s.version)+' · '+s.title+' · '+sceneLocation(tree,s.id);
      const el=sceneToggle(list,label);
      el.parentElement.append(element('small',s.usageScenario));
      picks.push({s,el,search:[label,git?.url,git?.path].join(' ').toLowerCase()});
    }
    query.oninput=()=>{all.checked=false;for(const {el,search} of picks)el.parentElement.hidden=!search.includes(query.value.toLowerCase())};
    all.onchange=()=>{for(const {el} of picks)if(!el.parentElement.hidden)el.checked=all.checked};
    show('添加成员到 '+group.name,box,async()=>{
      const next=structuredClone(tree);
      const selected=picks.filter(p=>p.el.checked);
      if(!selected.length)throw new Error('请选择成员');
      for(const {s} of selected){
        const p=next.placements.find(p=>p.id===s.id);
        if(p)p.groups.push(group.id);else setPlacement(next,s,[group.id]);
      }
      await save(next);
    },'保存草稿');
  }
  function remove(p,group){
    const box=element('div',null,'scene-options');
    const rest=p.groups.filter(id=>id!==group.id);
    const choice=rest.length?null:sceneSelect(box,'移除最后一个入口后',[{id:'pause',name:'暂停分发'},{id:'root',name:'转为独立发布'}],'pause',null);
    box.prepend(element('p','从 '+group.name+' 移除 '+p.id));
    show('移除成员',box,async()=>{
      const next=structuredClone(tree);
      setPlacement(next,p,choice?.value==='root'?null:rest);
      await save(next);
    },'保存草稿');
  }
  function display(){
    nav.replaceChildren();body.replaceChildren();toolbar.replaceChildren();
    const g=find(sceneFocus);
    function branch(id,level){
      const group=find(id);
      const btn=button(group?(group.enabled?'▸ ':'停用 · ')+group.name:'全部入口',()=>{sceneFocus=id;display()});
      btn.style.paddingLeft=Math.min(level*15+10,110)+'px';
      if(sceneFocus===id)btn.setAttribute('aria-current','true');
      nav.append(btn);
      for(const child of tree.groups)if(child.parent===id)branch(child.id,level+1);
    }
    branch('',0);
    toolbar.append(element('span','线上 v'+active.version,'state'),button('新建场景组',()=>editor()),
      button('场景试算',()=>sceneSimulate(tree,versions,queue)),button('历史版本',history));
    const changed=JSON.stringify(tree)!==JSON.stringify(active.tree);
    if(changed)toolbar.append(element('span','有未发布草稿','state state-candidate'),button('审核发布',publish,'primary'));
    body.append(element('h2',g?g.name:'独立 Skill 与暂停项'));
    if(g){
      const controls=element('div',null,'controls');
      controls.append(button('编辑 / 移动',()=>editor(g)),button('复制',()=>editor(g,true)),
        button('添加 Skill',()=>add(g),'primary'));
      if(!tree.groups.some(x=>x.parent===g.id)&&!tree.placements.some(p=>p.groups.includes(g.id)))
        controls.append(button('删除空组',()=>save({...tree,groups:tree.groups.filter(x=>x.id!==g.id)},g.parent),'danger'));
      body.append(controls);
      for(const node of sceneTrail(tree,g.id))body.append(textWithSub(node.name+' · '+node.id,node.description),
        element('p',(node.prefix?'项目以 '+node.prefix+' 开头'+(node.ignoreCase?'（忽略大小写）':'')+(node.allowNamedPrefixException?'，允许点名豁免':'')+'。':'')+node.usageScenario));
    }
    const rows=[];
    const ids=new Set([...latest.keys(),...tree.placements.map(p=>p.id)]);
    for(const id of ids){
      const p=tree.placements.find(x=>x.id===id);
      if(g?!p?.groups.includes(g.id):p?.groups.length)continue;
      const s=(p?versions.find(v=>v.skill.id===id&&v.skill.version===p.version&&v.status==='PUBLISHED'):latest.get(id))?.skill;
      const controls=element('div',null,'actions');
      if(s)controls.append(button('位置',()=>editMembership(draft,[s],refresh)));
      const update=latest.get(id)?.skill;
      if(p&&update&&update.version!==p.version)controls.append(button('更新到 v'+update.version,()=>editMembership(draft,[update],refresh)));
      if(g)controls.append(button('移除',()=>remove(p,g)));
      rows.push([textWithSub(id+' v'+(p?.version||s?.version),!p&&queue.some(q=>q.id===id)?'待入组 · 暂停分发':sceneLocation(tree,id)),s?s.usageScenario||'请补充场景':'版本失效',controls]);
    }
    body.append(table(['成员与位置','使用场景','操作'],rows,'暂无直属成员','可添加已发布的 Skill 或创建下级组。'));
  }
  function history(){
    const box=element('div',null,'scene-options');
    const choice=sceneSelect(box,'已发布目录',Array.from({length:active.version},(_,i)=>({id:''+(active.version-i),name:'版本'})),'',null);
    const summary=element('p');box.append(summary);
    async function inspect(){
      const data=await api(scenePath+'/'+choice.value);
      summary.textContent=[data.time,data.reviewer,data.reason,data.tree.groups.map(g=>g.name).join('、')].join(' · ');
    }
    choice.onchange=()=>inspect().catch(e=>notice(e.message,true));
    if(active.version)choice.onchange();else summary.textContent='尚未发布';
    show('发布历史',box,active.version?async()=>save((await api(scenePath+'/'+choice.value)).tree,''):null,'替换当前草稿');
  }
  function publish(){
    const box=element('div',null,'scene-options');
    for(const key of ['groups','placements']){
      const before=active.tree[key],after=tree[key];
      for(const id of new Set([...before,...after].map(x=>x.id))){
        const a=before.find(x=>x.id===id),b=after.find(x=>x.id===id);
        if(JSON.stringify(a)===JSON.stringify(b))continue;
        const desc=(v,t)=>key==='groups'?(v?[v.parent||'根',v.name,v.description,v.usageScenario,v.prefix,v.ignoreCase?'忽略大小写':'区分大小写',v.enabled?'启用':'停用',v.allowNamedPrefixException?'可豁免':'不可豁免'].join(' · '):'无')
          :sceneLocation(t,id)+(v?' v'+v.version:'');
        box.append(textWithSub(id,desc(a,active.tree)+' → '+desc(b,tree)));
      }
    }
    for(const id of new Set([...active.tree.placements,...tree.placements].map(p=>p.id))){
      const from=sceneLocation(active.tree,id),to=sceneLocation(tree,id);
      if(from!==to)box.append(element('p',id+' · '+from+' → '+to,'sub'));
    }
    const reviewer=field(box,'审核人'),reason=field(box,'变更原因');
    const ok=sceneToggle(box,'已核对所有路径和变更范围');
    show('发布整个目录草稿',box,async()=>{
      await api(scenePath+'/publish',{method:'POST',body:{key:draft.key,reviewer:reviewer.value,reason:reason.value,confirmed:ok.checked}});
      await refresh(); notice('目录已发布。');
    },'确认发布');
  }
  display();
  return main;
}

// 只在浏览器试算结构化条件。自由文本由试算者逐项核对。
function sceneSimulate(tree,versions,queue) {
  const box=element('div',null,'scene-options');
  const project=field(box,'模拟项目名（留空表示未知）');
  project.required=false;
  const task=field(box,'模拟任务（供下方人工核对）');
  task.required=false;
  const named=field(box,'仅使用指定 Skill ID（可选）');
  named.required=false;
  const ban=sceneToggle(box,'用户禁止使用 Skill');
  const results=element('div');
  const decisions=new Map();
  box.append(element('p','项目前缀由本页试算。请对照任务，逐项勾选符合使用场景且没有命中排除条件的候选。未确认时停止该路径。','sub'),results);
  function update(){
    results.replaceChildren();
    const requested=named.value.trim();
    const output=new Set();
    const latest=scenePublished(versions);
    function verify(key,name,rule){
      const yes=sceneToggle(results,name+' · '+rule,decisions.get(key));
      yes.onchange=()=>{ decisions.set(key,yes.checked); update() };
      return yes.checked;
    }
    function visit(parent,trail){
      for(const g of tree.groups.filter(g=>g.parent===parent&&g.enabled)){
        const name=trail+g.name;
        if(requested&&!tree.placements.some(p=>p.id===requested&&p.groups.some(id=>sceneTrail(tree,id).includes(g))))continue;
        const norm=x=>g.ignoreCase?x.toLowerCase():x;
        const matches=!g.prefix||norm(project.value.trim()).startsWith(norm(g.prefix));
        if(!matches&&!(requested&&g.allowNamedPrefixException)){
          results.append(element('p',name+' · 前缀条件未通过，停止展开','sub'));continue;
        }
        if(verify('group:'+g.id,name+(matches?'':'（本层点名豁免）'),g.usageScenario)) visit(g.id,name+' / ');
      }
      for(const [id,v] of latest){
        if(requested&&id!==requested)continue;
        const p=tree.placements.find(p=>p.id===id);
        if(parent?!p?.groups.includes(parent):p||queue.some(q=>q.id===id))continue;
        const s=p?versions.find(e=>e.status==='PUBLISHED'&&e.skill.id===id&&e.skill.version===p.version)?.skill:v.skill;
        if(s?.usageScenario?.trim()&&verify('skill:'+id,trail+id,s.usageScenario))output.add(id);
      }
    }
    if(!ban.checked)visit('','');
    results.prepend(element('h3','预计获取正文 · '+([...output].join('、')||'无')));
  }
  for(const f of [task,project,named,ban])f.oninput=()=>{decisions.clear();update()};
  update();
  show('目录草稿试算',box,null);
}
