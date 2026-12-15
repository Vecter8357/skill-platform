// Run the served management UI against the isolated Java test service. Reuse its real pinned scan.
const {JSDOM} = require('jsdom');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const {base, token, scan} = JSON.parse(fs.readFileSync(0,'utf8'));
assert.match(base,/^http:\/\/127\.0\.0\.1:\d+$/);
const local = (path,options={})=>{
  const url = new URL(path,base);
  assert.equal(url.origin,base);
  return fetch(url,{...options,redirect:'error'});
};
(async()=>{
  const dom=new JSDOM(await (await local('/')).text(),{url:base+'/#git',runScripts:'outside-only'});
  const w=dom.window, d=w.document;
  const expected=scan.candidates.filter(c=>c.disposition==='DRAFT');
  let payload, result;
  w.Headers=Headers;
  w.fetch=async(path,options)=>{
    if(path==='/v1/skill-admin/git/scan') return Response.json(scan);
    options.headers.set('Authorization','Bearer '+token);
    if(path==='/v1/skill-admin/git/import') {
      payload=JSON.parse(options.body);
      const response=await local(path,options);
      result=await response.clone().json();
      return response;
    }
    return local(path,options);
  };
  for(const tag of d.querySelectorAll('script[src]')) {
    const js=await (await local(tag.src)).text();
    vm.runInContext(js,dom.getInternalVMContext(),{filename:tag.src});
  }
  const waitFor=async(condition)=>{
    const deadline=Date.now()+45000;
    while(!condition()){
      if(Date.now()>deadline) throw Error(d.querySelector('#notice').textContent || 'UI timeout');
      await new Promise(resolve=>setTimeout(resolve,25));
    }
  };
  const click=text=>[...d.querySelectorAll('button')].find(b=>b.textContent===text).click();
  await waitFor(()=>d.querySelector('input[type=url]'));
  d.querySelector('input[type=url]').value=scan.url;
  click('扫描仓库');
  await waitFor(()=>d.querySelectorAll('tbody tr').length===scan.candidates.length);
  click('导入为草稿');
  await waitFor(()=>result);
  assert.deepEqual(result.failures,[]);
  assert.equal(result.created,expected.length);
  assert.equal(payload.selections.length,expected.length);
  for(const [i,c] of expected.entries()) {
    const item=payload.selections[i];
    assert.equal(item.path,c.path);
    assert.equal(item.usageScenario,c.suggestion.replace(/\r\n?/g,'\n').trim());
    assert.deepEqual(item.files,c.available);
    assert.deepEqual(item.required,c.required);
  }
  await waitFor(()=>w.location.hash==='#skills' && d.querySelectorAll('tbody tr').length===expected.length);
  console.log('Live UI PASS',result.created,'drafts,',payload.selections.reduce((n,r)=>n+r.files.length,0),
    'files, max per skill',Math.max(...expected.map(c=>c.available.length)),'request bytes',Buffer.byteLength(JSON.stringify(payload)));
  dom.window.close();
})().catch(e=>{console.error(e);process.exitCode=1});
