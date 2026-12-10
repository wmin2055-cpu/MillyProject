"""MailOps 二期端到端测试（Playwright + 真实后端 + 真实 PostgreSQL）。

覆盖 docs/qa/二期测试用例.md 中的 UI 可执行条目：登录/登出/权限、模板编辑、
分类校验、圈选估算、群发提交、进度展示、失败明细、边界与异常。

用法：
  /opt/data/.venv/bin/python scripts/e2e/run_e2e.py [BASE_URL]
  BASE_URL 默认 http://127.0.0.1:8090

环境变量：
  QA_SHOT_DIR   截图目录（默认 <repo>/docs/qa/failures）
  PLAYWRIGHT_BROWSERS_PATH  浏览器目录（默认 /opt/data/pw-browsers）

退出码：0 全部通过；1 有失败（失败截图已落盘）。
"""
import json
import os
import re
import sys
import time

from playwright.sync_api import sync_playwright

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8090").rstrip("/")
REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SHOT_DIR = os.environ.get("QA_SHOT_DIR", os.path.join(REPO, "docs/qa/failures"))
os.makedirs(SHOT_DIR, exist_ok=True)

results = []
page_errors = []
# 故意注入故障（明细 500 / 超长文本 500）期间产生的错误不计入「未捕获错误」断言，
# 否则用故障换来的报错会把正常断言带红。窗口外的错误才算缺陷。
fault_window = {"on": False}


def on_pageerror(e):
    if not fault_window["on"]:
        page_errors.append("PAGEERROR " + str(e)[:200])


def on_console(m):
    if m.type == "error" and "Failed to load resource" not in m.text and not fault_window["on"]:
        page_errors.append(m.text[:200])


def check(case_id, name, ok, detail=""):
    results.append((case_id, name, bool(ok), detail))
    mark = "PASS" if ok else "FAIL"
    print(f"{mark} [{case_id}] {name}" + (f"  {detail}" if detail else ""))
    return ok


def fail_shot(page, case_id):
    """失败时把现场截下来，文件名带用例编号，便于报告引用。"""
    try:
        path = os.path.join(SHOT_DIR, f"{case_id}.png")
        page.screenshot(path=path, full_page=True)
        print(f"     截图: {path}")
        return path
    except Exception as e:  # 页面已崩也要留下记录
        print(f"     截图失败: {e}")
        return None


def shot(page, name):
    path = os.path.join(SHOT_DIR, name + ".png")
    page.screenshot(path=path, full_page=True)
    return path


def new_ctx(browser, user=None, pw=None, viewport=(1440, 900)):
    ctx = browser.new_context(viewport={"width": viewport[0], "height": viewport[1]})
    page = ctx.new_page()
    page.on("pageerror", on_pageerror)
    page.on("console", on_console)
    if user:
        ui_login(page, user, pw)
    return ctx, page


def ui_login(page, user, pw):
    page.goto(BASE + "/#/login", wait_until="networkidle")
    page.fill("input[placeholder*='账号']", user)
    page.fill("input[type='password']", pw)
    page.click("button:has-text('登录')")
    page.wait_for_url(re.compile(r"#/campaigns"), timeout=20000)
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(700)


def api(ctx, method, path, body=None):
    """走浏览器上下文的 cookie，调后端接口取事实（不替代 UI 断言）。"""
    r = ctx.request.fetch(BASE + "/api" + path, method=method,
                          data=json.dumps(body) if body is not None else None,
                          headers={"Content-Type": "application/json"} if body is not None else {})
    try:
        return r.status, json.loads(r.text())
    except Exception:
        return r.status, r.text()


BLOCKS_FAIL = [
    {"id": "brand", "on": True, "type": "brand", "order": 0,
     "brandName": "MILLY STUDIO", "title": "QA 失败批次", "subtitle": "footer 缺退订文案"},
    {"id": "footer", "on": True, "type": "footer", "order": 99,
     "copyright": "© 2026 Milly Studio", "unsubscribeText": "",
     "privacyUrl": "https://example.com/privacy"},
]


def make_failing_batch(ctx):
    """按合规路径现造一个「全部失败」批次：页脚没有退订文案 → TEMPLATE_INVALID。

    不依赖库里的历史批次号（库会被并行任务重建）。
    """
    st, tpl = api(ctx, "POST", "/templates", {
        "name": "QA失败复现", "type": "营销转化", "subject": "QA-失败复现",
        "sender": "Milly Studio <no-reply@example.com>", "enabled": True, "blocks": BLOCKS_FAIL})
    st, camp = api(ctx, "POST", "/campaigns", {
        "templateId": tpl.get("id"), "name": "QA失败复现", "type": "营销转化",
        "subject": "QA-失败复现", "sender": "Milly Studio <no-reply@example.com>",
        "segments": ["high"], "excludeRules": {"unsubscribed": True, "internal": True},
        "scheduleType": "now", "rate": 10000, "priority": "normal",
        "blocks": BLOCKS_FAIL, "confirmed": True})
    bn = camp.get("batchNo")
    if not bn:
        return None, camp
    # 只等「构建完成」，不等发送终结：构建本身有 P1 竞态（见报告 P1），
    # 卡在 building 的批次永远到不了终态，用终态等待会把 30 秒耗光并误报 D08 失败。
    st, d = api(ctx, "GET", f"/campaigns/{bn}")
    for _ in range(20):
        if d.get("build_status") == "done":
            break
        time.sleep(1)
        st, d = api(ctx, "GET", f"/campaigns/{bn}")
    # 构建完成后还要等发送终结：页脚缺退订文案是在投递阶段才失败的，
    # 只等 build_status=done 会拿到 status=sending、fail=0 的中间态。
    p = {}
    for _ in range(40):
        st, p = api(ctx, "GET", f"/campaigns/{bn}/progress")
        if p.get("status") in ("sent", "partial", "failed"):
            break
        time.sleep(1)
    p["build_status"] = d.get("build_status")
    return bn, p


with sync_playwright() as pw_ctx:
    browser = pw_ctx.chromium.launch()

    # ==========================================================
    # A. 登录 / 登出 / 权限（M1）
    # ==========================================================
    ctx, page = new_ctx(browser)
    for path, cid in [("/#/campaigns", "A01"), ("/#/editor", "A01"), ("/#/target", "A01"),
                      ("/#/detail/B20261209-01", "A01"), ("/#/segments", "A01")]:
        page.goto(BASE + path, wait_until="networkidle")
        page.wait_for_timeout(900)
        ok = "#/login" in page.url and page.url.rstrip("/").endswith("#/login")
        if not check(cid, f"未登录访问 {path} 跳登录且 URL 不残留业务页", ok, page.url):
            fail_shot(page, f"{cid}-redirect")
            break

    page.fill("input[placeholder*='账号']", "operator")
    page.fill("input[type='password']", "wrong-pass-123")
    page.click("button:has-text('登录')")
    try:
        page.wait_for_selector(".login-err", timeout=8000)
        err = page.inner_text(".login-err").strip()
    except Exception:
        err = ""
    if not check("A02", "错误口令提示「账号或密码错误」且不暴露账号是否存在",
                 "#/login" in page.url and "账号或密码错误" in err, err[:60]):
        fail_shot(page, "A02-login-error")
    ctx.close()

    # operator：可建/可发，但无删除
    ctx, page = new_ctx(browser, "operator", "Operator@12345")
    body = page.inner_text("body")
    check("A03", "operator 有「新建群发任务」入口", "新建群发任务" in body)
    check("A04", "operator DOM 中无「删除」批次按钮（M1-AC4）",
          page.locator("button:has-text('删除')").count() == 0,
          page.locator("button:has-text('删除')").count())
    check("A05", "operator 顶栏显示角色「运营」", "运营" in body)
    check("A06", "列表页出现模拟发送横幅（mode=simulated）", "模拟发送" in body)
    rows = page.locator(".el-table__body tr").count()
    if not check("A07", "批次列表加载出数据行", rows > 0, f"{rows} 行"):
        fail_shot(page, "A07-list-empty")
    shot(page, "E2E-list-operator")

    # 登出
    page.click(".logout-btn")
    page.wait_for_selector(".el-message-box", timeout=8000)
    page.click(".el-message-box__btns button:has-text('退出')")
    page.wait_for_url(re.compile(r"#/login"), timeout=15000)
    page.wait_for_timeout(800)
    check("A08", "登出后回到登录页", "#/login" in page.url, page.url)
    page.goto(BASE + "/#/campaigns", wait_until="networkidle")
    page.wait_for_timeout(1000)
    if not check("A09", "登出后访问列表页再次被拦截（会话已销毁）", "#/login" in page.url, page.url):
        fail_shot(page, "A09-logout-session")
    ctx.close()

    # viewer：只读
    ctx, page = new_ctx(browser, "viewer", "Viewer@12345")
    body = page.inner_text("body")
    check("A10", "viewer 无「新建群发任务」入口（需 campaign:send）", "新建群发任务" not in body)
    check("A11", "viewer 无「删除」批次按钮（需 batch:delete）",
          page.locator("button:has-text('删除')").count() == 0)
    check("A12", "viewer 顶栏显示角色「只读」", "只读" in body)
    page.goto(BASE + "/#/segments", wait_until="networkidle")
    page.wait_for_timeout(1500)
    sbody = page.inner_text("body")
    check("A13", "viewer 进分类页可看到分类与人数（不 403 白屏）",
          "高积分用户" in sbody and not page.locator(".el-result").count())
    check("A14", "viewer 分类页「保存阈值」禁用",
          page.locator("button:has-text('保存阈值')").is_disabled())
    shot(page, "E2E-segments-viewer")
    ctx.close()

    # admin：可见删除、可改阈值
    ctx, page = new_ctx(browser, "admin", "Admin@12345")
    check("A15", "admin 可见「删除」批次按钮", page.locator("button:has-text('删除')").count() > 0)
    page.goto(BASE + "/#/segments", wait_until="networkidle")
    page.wait_for_timeout(1500)
    check("A16", "admin 分类页「保存阈值」可用",
          page.locator("button:has-text('保存阈值')").is_enabled())
    ctx.close()

    # ==========================================================
    # B. 分类阈值校验（P3，S1）
    # ==========================================================
    ctx, page = new_ctx(browser, "admin", "Admin@12345")
    page.goto(BASE + "/#/segments", wait_until="networkidle")
    page.wait_for_timeout(1500)
    # 高积分下限改成 200，与「中积分 100~499」重叠 → 应被拦截并给出重叠提示
    high_input = page.locator(".dim-group").first.locator("tbody tr").first.locator("input").first
    high_input.click()
    high_input.press("Control+a")
    high_input.type("200")
    page.locator("button:has-text('保存阈值')").click()
    page.wait_for_timeout(2500)
    # 校验错误通过 ElMessage 弹出（不是页内 el-alert），两处都收，避免断言依赖实现细节
    alert_txt = " ".join(a.inner_text() for a in page.locator(".page-card .el-alert").all())
    msg_txt = " ".join(m.inner_text() for m in page.locator(".el-message").all())
    combined = alert_txt + " " + msg_txt
    if not check("B01", "阈值区间重叠被拒绝并显示错误原因（S1 校验）",
                 "重叠" in combined or "冲突" in combined, combined.replace("\n", " ")[:90]):
        fail_shot(page, "B01-segment-overlap")
    st, _ = api(ctx, "POST", "/segments/manage", [])
    check("B02", "admin 保存阈值接口 200", st == 200, st)
    page.click("button:has-text('恢复默认阈值')")
    page.wait_for_timeout(1800)
    check("B03", "恢复默认阈值后提示成功", "默认" in page.inner_text("body"))
    shot(page, "E2E-segments-admin")
    ctx.close()

    # ==========================================================
    # C. 模板编辑 → 圈选 → 提交（P2/P4）
    # ==========================================================
    ctx, page = new_ctx(browser, "operator", "Operator@12345")
    page.goto(BASE + "/#/editor", wait_until="networkidle")
    page.wait_for_selector("input[placeholder*='仅后台展示']", timeout=15000)
    page.wait_for_timeout(1200)
    check("C01", "编辑器显示实际发件人邮箱与模拟提示",
          "实际投递使用" in page.inner_text("body") and "模拟发送" in page.inner_text("body"))

    tpl_name = "QA-E2E-" + str(int(time.time()))
    page.fill("input[placeholder*='仅后台展示']", tpl_name)
    page.fill("input[placeholder*='Subject']", "QA E2E 主题")
    # 主标题必填，否则预览有告警但不阻塞；这里填上以走完整渲染
    page.fill("input[placeholder='主标题']", "QA 端到端")
    page.wait_for_timeout(900)
    shot(page, "E2E-editor")

    page.click("button:has-text('保存并去群发')")
    page.wait_for_url(re.compile(r"#/target"), timeout=25000)
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(1500)
    check("C02", "保存后进入群发选择页并回显模板", tpl_name in page.inner_text("body"), tpl_name)
    check("C03", "未选分类时「确认群发」禁用（0 人不得提交）",
          page.locator("button:has-text('确认群发')").is_disabled())

    cards = page.locator(".seg-card")
    if not check("C04", "分类卡片加载（与分类管理同源）", cards.count() >= 7, cards.count()):
        fail_shot(page, "C04-seg-cards")
    cards.first.click()
    page.wait_for_timeout(1600)
    tbody = page.inner_text("body")
    check("C05", "选择分类后显示真实明细口径人数", "真实明细口径" in tbody, "")

    # 取消选择 → 人数归零、按钮重新禁用（历史 bug 回归）
    cards.first.click()
    page.wait_for_timeout(1600)
    total_txt = page.locator(".sum-num").inner_text().strip()
    if not check("C06", "取消选择后人数归零且按钮重新禁用（回归）",
                 total_txt in ("0", "0.0") and page.locator("button:has-text('确认群发')").is_disabled(),
                 total_txt):
        fail_shot(page, "C06-estimate-zero")

    # 单人搜索 + 与分类重叠去重
    cards.first.click()
    page.wait_for_timeout(1500)
    seg_only = int(page.locator(".sum-num").inner_text().replace(",", ""))
    page.fill("input[placeholder*='昵称或邮箱关键字']", "sunny")
    page.wait_for_timeout(1200)
    cand = page.locator(".cand-item").first
    if cand.count():
        cand.click()
        page.wait_for_timeout(1800)
    with_picked = int(page.locator(".sum-num").inner_text().replace(",", ""))
    check("C07", "单人添加与分类重叠时人数不重复累加（去重并集）",
          with_picked <= seg_only + 1, f"分类 {seg_only} → 加单人后 {with_picked}")
    shot(page, "E2E-target")

    # 二次确认弹窗
    page.click("button:has-text('确认群发')")
    page.wait_for_selector(".el-dialog", timeout=15000)
    page.wait_for_timeout(1200)
    dlg = page.inner_text(".el-dialog")
    for kw in ["收件人数量", "邮件主题", "发送时机", "排除规则", "发送速率"]:
        check("C08", f"二次确认弹窗含「{kw}」", kw in dlg)
    shot(page, "E2E-confirm")

    page.click("button:has-text('确认发送')")
    page.wait_for_url(re.compile(r"#/detail/"), timeout=30000)
    batch_no = page.url.split("/detail/")[-1].split("?")[0]
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(2500)
    if not check("C09", "提交后跳转详情页并带批次号", bool(batch_no), batch_no):
        fail_shot(page, "C09-submit")
    shot(page, "E2E-detail-new")

    # ==========================================================
    # D. 进度展示与明细（P5，M8/S3）
    # ==========================================================
    dbody = page.inner_text("body")
    check("D01", "详情页显示模拟发送不可当成送达的提示", "模拟发送" in dbody and "未真实投递" in dbody)
    labels = [e.strip() for e in page.locator(".stat-lbl").all_inner_texts()]
    check("D02", "统计卡标签用「提交成功率」，不出现「送达率」（M8-AC2/AC4）",
          any("提交成功率" in l for l in labels) and not any("送达率" in l for l in labels), labels)
    check("D03", "统计卡齐备（总数/成功/失败/进行中）",
          all(any(k in l for l in labels) for k in ["收件人总数", "提交成功", "失败", "进行中"]), labels)

    # 等批次进终态
    final = None
    for _ in range(30):
        st, p = api(ctx, "GET", f"/campaigns/{batch_no}/progress")
        final = p
        if p.get("status") in ("sent", "partial", "failed"):
            break
        time.sleep(2)
    check("D04", "批次进入终态（sent/partial/failed）",
          final and final.get("status") in ("sent", "partial", "failed"),
          final.get("status") if final else "None")
    check("D05", "进度 100% 且计数恒等 ok+fail+inflight=total",
          final and final.get("progressPct") == 100.0 and
          final.get("ok", 0) + final.get("fail", 0) + final.get("inflight", 0) == final.get("total"), final)

    page.reload(wait_until="networkidle")
    page.wait_for_timeout(2000)
    table_txt = page.locator(".detail-grid .el-table").inner_text()
    check("D06", "收件人明细表邮箱脱敏（a***@example.com）",
          "***@" in table_txt and "sunny_xx@example.com" not in table_txt,
          table_txt.replace("\n", " ")[:80])
    # S3-AC3：页面不得出现完整邮箱。右侧「单独添加的收件人」列表是明文邮箱，单列一条断言。
    page_all = page.inner_text("body")
    leaks = [l.strip() for l in page_all.split("\n")
             if re.match(r"^[^@\s*]+@[^@\s*]+\.\w+$", l.strip()) and "***" not in l]
    if not check("D06b", "整页不含完整邮箱（S3-AC3：DOM 与响应均不得泄露）",
                 not leaks, leaks[:3]):
        fail_shot(page, "D06b-email-leak")
    sel = page.locator(".detail-grid .sec-head .el-select").inner_text().strip()
    check("D07", "明细筛选默认显示「全部」而非占位符「请选择」（回归）", sel == "全部", repr(sel))

    # ---- 现造失败批次，验证失败明细与失败卡入口 ----
    fail_bn, fail_p = make_failing_batch(ctx)
    # 用批次终态判断，而不是 progress 里的 fail 计数：
    # 页脚缺退订文案时渲染在投递阶段才失败，fail 计数要等 worker 跑完才非零。
    if not check("D08", "构造失败批次成功（页脚缺退订文案 → TEMPLATE_INVALID）",
                 bool(fail_bn) and fail_p.get("build_status") == "done"
                 and fail_p.get("status") in ("partial", "failed"),
                 {k: fail_p.get(k) for k in ("status", "build_status", "total", "fail")}):
        fail_shot(page, "D08-fail-batch")
    else:
        page.goto(f"{BASE}/#/detail/{fail_bn}", wait_until="domcontentloaded")
        page.reload(wait_until="networkidle")
        page.wait_for_timeout(2200)
        fbody = page.inner_text("body")
        check("D09", "失败批次显示失败原因分布", "失败原因分布" in fbody and "TEMPLATE_INVALID" in fbody)
        fail_card = page.locator(".stat-card").nth(2)
        check("D10", "统计卡「失败」带「查看明细」入口（S3 入口）",
              "查看明细" in fail_card.inner_text(), fail_card.inner_text().replace("\n", " "))
        fail_card.click()
        page.wait_for_timeout(2000)
        sel2 = page.locator(".detail-grid .sec-head .el-select").inner_text().strip()
        check("D11", "点「失败」卡后筛选切到「失败」", sel2 == "失败", sel2)
        rows_txt = page.locator(".detail-grid .el-table__body").inner_text()
        check("D12", "失败筛选后每行显示错误码与原因",
              "TEMPLATE_INVALID" in rows_txt and "退订" in rows_txt, rows_txt.replace("\n", " ")[:120])
        shot(page, "E2E-detail-failed")

        # 明细接口 500：错误条 + 重试，且不得误报「暂无失败」
        def handler_500(route):
            route.fulfill(status=500, content_type="application/json",
                          body='{"code":"INTERNAL","message":"模拟故障：队列查询超时"}')
        fault_window["on"] = True   # 注入的 500 由本用例故意产生
        page.route(re.compile(r"/api/campaigns/[^/]+/recipients"), handler_500)
        page.locator(".detail-grid .sec-head .el-select").click()
        page.wait_for_timeout(400)
        page.locator(".el-select-dropdown:visible .el-select-dropdown__item").filter(
            has_text="全部").first.click()
        page.wait_for_timeout(2000)
        alert = page.locator(".detail-grid .el-alert")
        atxt = alert.inner_text() if alert.count() else ""
        check("D13", "明细 500 时出现错误提示条并透出后端 message",
              alert.count() >= 1 and "模拟故障" in atxt, atxt.replace("\n", " ")[:60])
        check("D14", "明细 500 时空态不得误报「暂无失败」",
              "暂无失败" not in page.locator(".detail-grid .el-table").inner_text())
        page.unroute(re.compile(r"/api/campaigns/[^/]+/recipients"))
        if alert.count():
            page.click(".detail-grid .el-alert button:has-text('重试')")
            page.wait_for_timeout(2000)
            check("D15", "点「重试」后错误条消失并恢复数据",
                  page.locator(".detail-grid .el-alert").count() == 0)
        fault_window["on"] = False
        shot(page, "E2E-detail-500-retry")

    # ==========================================================
    # E. 边界与异常（UI 可观察）
    # ==========================================================
    page.goto(BASE + "/#/detail/B-NOT-EXIST-999", wait_until="domcontentloaded")
    page.reload(wait_until="networkidle")   # 仅改 hash 不会触发路由重载，必须 reload
    page.wait_for_timeout(2500)
    check("E01", "不存在的批次显示「加载失败/批次不存在」卡片而非白屏",
          page.locator(".load-fail").count() == 1 and
          ("批次不存在" in page.inner_text("body") or "加载失败" in page.inner_text("body")),
          page.inner_text(".load-fail")[:70].replace("\n", " ") if page.locator(".load-fail").count() else "no card")
    shot(page, "E2E-detail-404")

    # 超长主题：后端未按字段长度校验，前端只能收到 500
    page.goto(BASE + "/#/editor", wait_until="networkidle")
    page.wait_for_selector("input[placeholder*='仅后台展示']", timeout=15000)
    page.wait_for_timeout(1000)
    page.fill("input[placeholder*='仅后台展示']", "QA-超长主题")
    page.fill("input[placeholder*='Subject']", "S" * 300)
    page.wait_for_timeout(400)
    fault_window["on"] = True   # 该 500 由本用例故意构造，其前端报错不进全局错误统计
    page.click("button:has-text('保存草稿')")
    page.wait_for_timeout(2200)
    fault_window["on"] = False
    msg = ""
    if page.locator(".el-message").count():
        msg = page.locator(".el-message").first.inner_text()
    check("E02", "超长主题(300 字)被受理或给出字段级提示（后端按列长校验，不得 500）",
          "服务端异常" not in msg, msg[:60])
    if "服务端异常" in msg:
        fail_shot(page, "E02-long-subject")

    # 375px 窄屏
    page.set_viewport_size({"width": 375, "height": 812})
    page.goto(BASE + "/#/campaigns", wait_until="networkidle")
    page.wait_for_timeout(1500)
    overflow = page.evaluate(
        "document.documentElement.scrollWidth > document.documentElement.clientWidth + 2")
    check("E03", "375px 窄屏无横向溢出", not overflow)
    shot(page, "E2E-375")
    ctx.close()

    # ==========================================================
    # F. 全局：不得有未捕获前端错误
    # ==========================================================
    if not check("F01", "全流程无未捕获前端 JS 错误", not page_errors, page_errors[:3]):
        print("     错误详情:", page_errors[:5])

    browser.close()

# ---------------- 汇总 ----------------
total = len(results)
passed = sum(1 for _, _, ok, _ in results if ok)
print("\n" + "=" * 66)
print(f"E2E SUMMARY  {passed}/{total} passed   failed={total - passed}")
if passed != total:
    print("失败用例：")
    for cid, name, ok, detail in results:
        if not ok:
            print(f"  [{cid}] {name}  {detail}")
    print(f"失败截图目录: {SHOT_DIR}")
print("=" * 66)
sys.exit(0 if passed == total else 1)
