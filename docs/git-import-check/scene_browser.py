"""Headless browser running the packaged admin UI on a temporary loopback-only H2 database."""
import os, secrets, socket, subprocess, tempfile, time, json
from pathlib import Path
from urllib.request import Request, build_opener, ProxyHandler
from playwright.sync_api import sync_playwright

root=Path(__file__).resolve().parents[2]
target=root/"target"
agent,admin=secrets.token_hex(24),secrets.token_hex(24)
web=build_opener(ProxyHandler({}))
with socket.socket() as sock:
    sock.bind(("127.0.0.1",0))
    port=sock.getsockname()[1]
base="http://127.0.0.1:"+str(port)

def call(path,data=None,token=admin):
    req=Request(base+path, data=None if data is None else json.dumps(data).encode(),
                headers={"Content-Type":"application/json","Authorization":"Bearer "+token})
    with web.open(req,timeout=12) as response:
        return json.load(response)

def exercise(browser):
    page=browser.new_page(viewport={"width":1330,"height":880})
    page.set_default_timeout(6000)
    errors=[]
    page.on("pageerror",lambda e: errors.append(str(e)))
    page.goto(base+"/#scenes")
    page.locator("#authorization").click()
    page.locator("#dialog input").fill(admin)
    def click(text):
        page.get_by_role("button",name=text,exact=True).click()
    def submit():
        page.locator('#submit').click()
        page.locator('#dialog').wait_for(state="hidden")
    submit()
    for key in ["mc","web"]:
        click("新建场景组")
        form=page.locator('#dialog-content')
        form.locator('input:not([type=checkbox])').nth(0).fill(key)
        form.locator('input:not([type=checkbox])').nth(1).fill("组 "+key)
        form.locator('textarea').fill("研发任务" if key=="mc" else "前端页面")
        if key=="mc":
            form.locator('input:not([type=checkbox])').last.fill("mc")
            form.locator("input[type=checkbox]").nth(1).check()
        submit()
    page.locator('a[href="#git"]').click()
    page.locator('input[type=url]').fill('https://github.com/anbeime/skill.git')
    click('扫描仓库')
    page.locator('.git-list tbody tr').first.wait_for(timeout=120000)
    click('清空选择')
    row=page.locator('.git-list tbody tr').filter(has_text='frontend-design/frontend-design/SKILL.md').first
    row.locator('td:first-child input').check()
    page.locator('.git-batch select').select_option("group")
    page.locator('.git-batch .picker input').nth(1).check()
    click('导入为草稿')
    page.get_by_text('待入组',exact=True).first.wait_for()
    path="/v1/skill-admin/versions/frontend-design/1/"
    review=call(path+"review")
    call(path+"publish",dict(reviewKey=review['reviewKey'],reviewer="browser-test",dependenciesConfirmed=True,confirmed=True))
    query=dict(delivery='PREVIEW',summary='页面设计',intent='frontend-design')
    assert call('/v1/turns/begin',query,agent)['items']==[]
    page.locator('a[href="#scenes"]').click()
    page.locator('#content details summary').first.click()
    click('加入已审核的 1 项')
    page.get_by_text('已入草稿',exact=True).wait_for(state='attached')
    click('审核发布')
    for i,v in enumerate(["admin","browser-test"]):
        page.locator('#dialog-content input:not([type=checkbox])').nth(i).fill(v)
    page.locator('#dialog-content input[type=checkbox]').check()
    submit()
    page.get_by_text('线上 v1',exact=True).wait_for()
    click('▸ 组 web')
    page.screenshot(path=str(target/'scene-desktop.png'))
    for w in [1280,768,390,320]:
        page.set_viewport_size({"width":w,"height":800})
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth+1"),w
    page.screenshot(path=str(target/'scene-mobile.png'))
    click('场景试算')
    page.locator('#dialog-content input').first.fill("mc-web")
    for i in range(1,4):
        page.locator('#dialog-content input[type=checkbox]').nth(i).check()
    assert "预计获取正文 · frontend-design" in page.locator('#dialog-content').inner_text()
    click("关闭")
    info=call('/v1/turns/begin',query,agent)
    entry=info['items'][0]
    for expected in ('mc','web','frontend-design'):
        assert entry['id']==expected
        data=call('/v1/turns/skill',dict(turnId=info['turnId'],targets=[dict(ref=entry['ref'])]),agent)['results'][0]
        if expected!='frontend-design':
            assert 'guidance' not in data and len(data['items'])==1
            entry=data['items'][0]
    assert data['guidance']
    assert not errors,errors
    print("Browser PASS · create two levels, Git group import, review, held before release, publish, trial, 4 viewport widths, nested read")

with tempfile.TemporaryDirectory(prefix='scene-browser-') as cwd, (target/'scene-browser-jvm.log').open('wb') as log:
    env=dict(os.environ,SKILL_MEMORY_ADMIN_TOKEN=admin,SKILL_AGENT_TOKENS=agent,SKILL_PORT=str(port),
             SKILL_BIND_ADDRESS="127.0.0.1",SKILL_DB_URL="jdbc:h2:mem:scene_browser",
             ZHIPU_BASE_URL="http://127.0.0.1:1",ZHIPU_API_KEY="disabled")
    java=str(Path(os.environ["JAVA_HOME"])/"bin"/"java") if os.environ.get("JAVA_HOME") else "java"
    proc=subprocess.Popen([java,"-jar",str(target/'skill-platform-0.1.0-SNAPSHOT.jar'),
                           "--spring.config.location="+(target/"config/application.yml").as_uri()],
                          stdout=log,stderr=subprocess.STDOUT,stdin=subprocess.DEVNULL,env=env,cwd=cwd)
    try:
        for _ in range(100):
            if proc.poll() is not None: raise RuntimeError('browser fixture exited')
            try:
                assert call('/v1/skill-admin/versions')==[]
                break
            except OSError:
                time.sleep(.4)
        else:raise RuntimeError("startup timeout")
        with sync_playwright() as p:
            browser=p.chromium.launch(headless=True)
            try:exercise(browser)
            finally:browser.close()
    finally:
        proc.terminate()
        proc.wait(timeout=15)
