// Exercise the shipped scripts and DOM with isolated API fixtures. No network access.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const root = 'src/main/resources/static/';
const dom = new JSDOM(fs.readFileSync(root+'index.html','utf8'), {url:'http://localhost/#skills',runScripts:'outside-only'});
const w = dom.window, d = w.document;
w.Headers = Headers;
w.HTMLDialogElement.prototype.showModal = function(){ this.open = true };
w.HTMLDialogElement.prototype.close = function(){ this.open = false };
let submitted, published, edited, syncing;
const scene='仅在指定场景使用';
const item={available:['references/help.md'],required:['references/help.md'],selected:[],name:'front',id:'front',description:'<img src=x onerror="throw 1">',path:'front/SKILL.md',
  disposition:'DRAFT',usageScenario:'仅用于页面设计',otherFiles:0,suggestion:'仅用于页面设计'};
const git={url:'https://github.com/anbeime/skill.git',branch:'main',commit:'a'.repeat(40),path:item.path,originalName:'front',files:[],required:[]};
const skill={id:'front',version:1,title:'前端设计',content:'# 测试',usageScenario:scene};
const version={git,skill,status:'DRAFT',sources:[]};
const replies={
  '/skill-admin/scenes':()=>({active:{version:0,tree:{groups:[],placements:[]}},draft:{key:'test',tree:{groups:[],placements:[]}}}),
  '/skill-admin/versions':()=>[version],
  '/skill-admin/git/scan':()=>({...git,scanId:'s',skippedPaths:0,candidates:syncing ?
    [{...item,disposition:'UPDATE',usageScenario:scene},{...item,id:'other',path:'x/SKILL.md'}] :
    [item,{...item,path:'x/SKILL.md',disposition:'CHOOSE_SOURCE'}]}),
  '/skill-admin/git/import':body=>{
    submitted=body;
    if (body.selections.length===2) return {created:1,unchanged:0,failures:[{
      path:'x/SKILL.md',id:'front',reason:'必要附件路径无效 · ../missing.md'}]};
    return {created:1,unchanged:0,failures:[]};
  },
  '/skill-admin/versions/front/1/review':()=>({version,reviewKey:edited?'k2':'k',evidence:[]}),
  '/skill-admin/versions/front/1/scenario':body=>{edited=body;skill.usageScenario=body.usageScenario;return version},
  '/skill-admin/versions/front/1/publish':body=>{published=body;version.status='PUBLISHED';return skill}
};
w.fetch=async(path,options)=>{
  const fn=replies[path.slice(3)];
  assert.ok(fn,path);
  return {ok:true,json:async()=>fn(options.body?JSON.parse(options.body):null)};
};
for(const tag of d.querySelectorAll('script[src]')) {
  const path=root+tag.getAttribute('src').slice(1);
  require('node:vm').runInContext(fs.readFileSync(path,'utf8'),dom.getInternalVMContext(),{filename:path});
}
const wait=()=>new Promise(resolve=>setTimeout(resolve,30));
const click=text=>{const b=[...d.querySelectorAll('button')].find(x=>x.textContent===text);assert.ok(b,text);b.click()};
async function checkBatchReview() {
  const drafts = ['git','learned','incomplete','stale'].map(id=>({
    skill:{...skill, id, title:id, usageScenario:id==='incomplete'?'':scene},
    status:'DRAFT', sources:[], git:['git','stale'].includes(id)?{...git,otherFiles:1}:null
  }));
  const actions = [];
  replies['/skill-admin/versions']=()=>[version,...drafts];
  for (const draft of drafts) {
    const {id}=draft.skill, path='/skill-admin/versions/'+id+'/1/';
    const review=id==='learned'?{
      conflicts:[],changes:[],spec:{rules:[{id:'r',evidence:[]}]},
      support:[{ruleId:'r',level:'OBSERVED'}]
    }:null;
    replies[path+'review']=()=>({version:draft,review,reviewKey:id+'-key',evidence:[]});
    for(const op of ['publish','reject']) replies[path+op]=body=>{
      actions.push({id,op,body});
      if(id==='stale' && op==='publish') throw Error('审核材料已更新');
      draft.status=op==='publish'?'PUBLISHED':'REJECTED';
      return {};
    };
  }
  w.location.hash='skills'; await wait();
  const boxes=()=>[...d.querySelectorAll('#content tbody input[type=checkbox][aria-label^="选择 "]')];
  const all=d.querySelector('thead input');
  assert.equal(boxes().length,4);
  boxes()[1].click();
  assert.ok(all.indeterminate);
  all.click();
  assert.ok(boxes().every(box=>box.checked));
  click('批量发布'); await wait();
  assert.match(d.querySelector('#dialog-content').textContent,/incomplete.*使用场景/);
  assert.equal(d.querySelectorAll('.batch-draft').length,3);
  const form=d.querySelector('#dialog-form');
  form.querySelector('.batch-draft details').open=true;
  await wait();
  assert.match(form.textContent,/# 测试/);
  assert.equal(form.querySelectorAll('input[type=checkbox]').length,1);
  assert.equal(form.checkValidity(),false);
  const fields=form.querySelectorAll('input:not([type=checkbox])');
  assert.equal(fields.length,3);
  fields[0].value='tester'; fields[1].value='case-1'; fields[2].value='manual';
  assert.equal(form.checkValidity(),false);
  form.querySelector('input[type=checkbox]').click();
  click('确认发布 3 份'); await wait();
  assert.deepEqual(actions.map(a=>a.id),['git','learned','stale']);
  assert.equal(actions[0].body.dependenciesConfirmed,true);
  assert.equal(actions[1].body.dependenciesConfirmed,false);
  assert.equal(actions[2].body.dependenciesConfirmed,true);
  assert.equal(actions[0].body.reviewer,'tester');
  assert.equal(actions[1].body.reviewKey,'learned-key');
  assert.deepEqual(actions[1].body.rules,[{ruleId:'r',actionRef:'case-1',fallbackRef:'manual'}]);
  assert.match(d.querySelector('#notice').textContent,/已发布 2 份，失败 1 份，跳过 1 份/);
  assert.equal(boxes().length,2);
  assert.ok(boxes().every(box=>box.checked));
  click('批量驳回'); await wait();
  click('关闭');
  assert.equal(actions.length,3);
  click('批量驳回'); await wait();
  form.querySelector('textarea').value='需要补充证据';
  click('确认驳回 2 份'); await wait();
  assert.deepEqual(actions.slice(3),['incomplete','stale'].map(id=>({
    id,op:'reject',body:{reason:'需要补充证据',reviewKey:id+'-key'}
  })));
  assert.equal(boxes().length,0);
  console.log('Batch review PASS: selection, evidence, dependencies, partial failure, cancel, reject');
}
(async()=>{
  await wait();
  click('从 Git 导入'); await wait();
  d.querySelector('input[type=url]').value=git.url;
  click('扫描仓库'); await wait();
  assert.equal(d.querySelectorAll('tbody tr').length,2);
  assert.equal(d.querySelectorAll('img').length,0);
  assert.equal(d.querySelector('.git-item textarea').value,item.suggestion);
  assert.ok(d.querySelector('tbody .asset-choice input').checked);
  d.querySelector('.git-batch textarea').value=scene;
  click('替换已选项的上游建议和空白场景');await wait();
  assert.equal(d.querySelector('.git-item textarea').value,scene);
  d.querySelectorAll('tbody td:nth-child(3) input')[1].value='other';
  d.querySelectorAll('td:first-child input[type=checkbox]')[1].click();
  click('导入为草稿');await wait();
  assert.equal(submitted.selections.length,2);
  assert.ok(d.querySelector('#notice').textContent.includes('../missing.md'));
  assert.ok(d.querySelector('tbody .git-title > .inline-error').textContent.includes('x/SKILL.md'));
  assert.equal(d.querySelectorAll('tbody td:first-child input:checked').length,1);
  click('恢复默认选择');await wait();
  const pending = d.querySelector('.controls input[type=checkbox]');
  pending.click();
  assert.equal(d.querySelectorAll('tbody tr').length,1);
  assert.equal(d.querySelector('tbody tr td:first-child input').checked,false);
  pending.click();
  const front = [...d.querySelectorAll('tbody tr')].find(tr=>tr.querySelector('td:first-child input').checked);
  front.querySelector('.asset-choice input').click();
  assert.equal(front.querySelector('.asset-choice input').checked,false);
  [...front.querySelectorAll('button')].find(b=>b.textContent==='全选附件').click();
  click('导入为草稿');await wait();
  assert.deepEqual(submitted.selections,[{id:'front',path:item.path,usageScenario:scene,files:['references/help.md'],required:['references/help.md']}]);
  click('审核草稿');await wait();
  d.querySelector('dialog textarea').value='更新的场景';
  click('保存场景并重新审核');await wait();
  assert.equal(edited.reviewKey,'k');
  for (const field of d.querySelectorAll('dialog input[required]')) field.value='reviewer';
  click('确认发布');await wait();
  assert.equal(published.reviewKey,'k2');
  assert.equal(published.reviewer,'reviewer');
  syncing=true;
  click('查看详情');await wait();
  click('检查上游更新');await wait();
  assert.equal(d.querySelector('input[type=url]').value,git.url);
  click('扫描仓库');await wait();
  const items=[...d.querySelectorAll('tbody td:first-child input[type=checkbox]')];
  assert.deepEqual(items.map(i=>i.checked),[true,false]);
  assert.equal(d.querySelector('.git-item textarea').readOnly,true);
  console.log('UI PASS: scan, filter unsafe HTML, edit, batch, collision, import, re-review, publish, targeted sync');
  await checkBatchReview();
  dom.window.close();
})().catch(e=>{console.error(e,d.querySelector('#notice').textContent,d.querySelector('#dialog-error').textContent);process.exitCode=1;});
