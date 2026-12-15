const {JSDOM}=require('jsdom'),assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm');
const root='src/main/resources/static/';
const dom=new JSDOM(fs.readFileSync(root+'index.html','utf8'),{url:'http://localhost/#scenes',runScripts:'outside-only'});
const w=dom.window,d=w.document;
w.Headers=Headers;
w.structuredClone=structuredClone;
w.HTMLDialogElement.prototype.showModal=function(){this.open=true};
w.HTMLDialogElement.prototype.close=function(){this.open=false};
let draft={key:'x',tree:{groups:[],placements:[]}},active={version:0,tree:structuredClone(draft.tree)};
const versions=['a','b'].map(id=>({status:'PUBLISHED',skill:{id,version:1,title:id,usageScenario:'测试'}}));
w.fetch=async(path,options)=>{
  const input=options.body?JSON.parse(options.body):null;
  if(path.endsWith('/save')) draft={key:'y',tree:input.tree};
  if(path.endsWith('/publish')) active={version:1,tree:structuredClone(draft.tree)};
  return Response.json(path.endsWith('/versions')?versions:{draft,active});
};
for(const tag of d.querySelectorAll('script[src]'))
  vm.runInContext(fs.readFileSync(root+tag.getAttribute('src').slice(1),'utf8'),dom.getInternalVMContext());
const wait=()=>new Promise(r=>setTimeout(r,15));
const click=async(text)=>{
  const b=[...d.querySelectorAll('button')].find(el=>el.textContent===text);
  assert.ok(b,text+' '+d.body.textContent.slice(-230)); b.click(); await wait();
};
const fields=()=>d.querySelectorAll('#dialog-content input:not([type=checkbox]),#dialog-content textarea');
const checks=()=>d.querySelectorAll('#dialog-content input[type=checkbox]');
async function create(id){
  await click('新建场景组');
  const f=fields();f[0].value=id;f[1].value=id;f[3].value='测试研发';await click('保存草稿');
}
(async()=>{
  await wait();
  await create('mc');await create('web');
  assert.equal(draft.tree.groups[1].parent,'mc');
  await click('添加 Skill');checks()[0].click();await click('保存草稿');
  assert.equal(draft.tree.placements.length,2);
  await click('复制');fields()[0].value='copy';fields()[1].value='copy';await click('保存草稿');
  assert.deepEqual(draft.tree.placements[0].groups,['web','copy']);
  await click('编辑 / 移动');
  d.querySelector('#dialog-content select').value='';
  await click('保存草稿');assert.equal(draft.tree.groups[2].parent,'');
  await click('移除');await click('保存草稿');
  assert.equal(draft.tree.placements.find(p=>p.id==='a').groups.length,1);
  assert.equal(active.tree.groups.length,0);
  await click('场景试算');
  checks()[1].click();
  assert.ok(d.querySelector('#dialog-content').textContent.includes('web'));
  checks()[1].click();
  checks()[0].click();
  assert.equal(checks().length,1);
  await click('关闭');
  await click('审核发布');fields()[0].value='admin';fields()[1].value='test';checks()[0].click();
  await click('确认发布');assert.equal(active.version,1);
  console.log('Scene UI PASS: create, nest, batch, copy, move, remove, review');
})().catch(e=>{console.error(e);process.exitCode=1});
