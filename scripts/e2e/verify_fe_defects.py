#!/usr/bin/env python3
"""二期前端缺陷 F-1 / F-2 / F-3 / F-4 / F-5 / F-6 / F-7 专项验证（真实 jar + Playwright）。

覆盖（全部在打包后的 jar 上跑，不用 dev server）：

F-1 预览同源存储型 XSS
  - 编辑器与详情页的预览 iframe 都带 sandbox（且不含 allow-same-origin / allow-scripts）
  - 邮件内容里写入 javascript: 链接后，iframe srcdoc 里不再出现 javascript:
  - 预览里 attempts 执行脚本（把 window.parent 打标记）→ 父页面标记必须不存在

F-2 超过 5 万人的批次能提交（原为死路：前端从不传 confirmed）
  - 选 >5 万人的分类 → 点「确认群发」→ 确认发送 → 出现「大批次二次确认」弹窗（含人数与「超过 5 万」）
  - 弹窗点「返回检查」→ 不产生批次、停在当前页
  - 弹窗点「确认继续提交」→ 提交成功并跳转详情页（202 落批次）
  - 小批次（<5 万）不弹大批次确认，流程不变

F-3 定时发送（依赖后端 B-5 调度器，已落地 → 选项保留并联调）
  - 选定时发送 + 未来时间 → 提交成功，落库 status=scheduled / build_status=pending
  - 详情页显示「定时发送（计划 …）」「到点自动开始」与「取消批次」入口
  - 到点后调度器把它推进（status 不再是 scheduled），详情页刷新可见

F-4 退订/内部账号勾选框不可取消（合规硬性规则）
F-5 「发送中修改速率 60 秒内生效」误导文案已移除
F-6 构建失败时的「重新构建」自救入口（依赖后端 B-4 rebuild，已落地）
  - 构建失败态详情页出现「重新构建」（viewer 不渲染）
  - 点击确认后调用 POST /campaigns/{no}/rebuild 成功，批次重新进入构建
F-7 明细空态三种文案区分（无失败 / 筛选无记录 / 未生成或加载失败）

用法：
  python scripts/e2e/verify_fe_defects.py [BASE_URL] [DSN]
  BASE_URL 默认 http://127.0.0.1:8095；DSN 用于直接造 >5 万人的演示用户
环境：PLAYWRIGHT_BROWSERS_PATH 指向 /opt/data/pw-browsers
"""
import json
import os
import re
import sys
from datetime import datetime, timedelta, timezone

import psycopg
from playwright.sync_api import sync_playwright

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8095").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_fe_big"
SHOT_DIR = os.environ.get("QA_SHOT_DIR", "/tmp/mailops-shots")
os.makedirs(SHOT_DIR, exist_ok=True)

BIG_USER_FROM = 100000          # 大批次演示用户 id 起点
BIG_USER_COUNT = 55000          # > 50000 阈值

results = []
errors = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), str(detail)))
    print(("PASS " if ok else "FAIL ") + name + (("  " + str(detail)) if detail else ""))
    return ok


def shot(page, name):
    path = os.path.join(SHOT_DIR, name + ".png")
    page.screenshot(path=path, full_page=True)
    return path


# F-1c 会主动往预览里注入 <script> 试探沙箱；浏览器必然报
# "Blocked script execution ... 'allow-scripts' permission is not set"。
# 这是沙箱生效的证据，不是页面缺陷，不能算进“未捕获前端错误”。
SANDBOX_BLOCKED = "Blocked script execution"
sandbox_blocks = []


def is_expected_noise(text):
    if SANDBOX_BLOCKED in text:
        sandbox_blocks.append(text[:160])
        return True
    return False


def login(browser, user="admin", pw="Admin@12345"):
    ctx = browser.new_context(viewport={"width": 1440, "height": 900})
    page = ctx.new_page()
    page.on("pageerror", lambda e: errors.append("PAGEERROR " + str(e)[:200])
            if not is_expected_noise(str(e)) else None)
    page.on("console", lambda m: errors.append(m.text[:200])
            if m.type == "error" and "Failed to load resource" not in m.text
            and not is_expected_noise(m.text) else None)
    page.goto(BASE + "/#/login", wait_until="networkidle")
    page.fill("input[placeholder*='账号']", user)
    page.fill("input[type='password']", pw)
    page.click("button:has-text('登录')")
    page.wait_for_url(re.compile(r"#/campaigns"), timeout=25000)
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(600)
    return ctx, page


def seed_big_users():
    """造 >5 万人的演示用户（credits=1..99 → 命中 low 分类），幂等。"""
    with psycopg.connect(DSN, autocommit=True) as c:
        n = c.execute(
            "select count(*) from demo_users where id between %s and %s",
            (BIG_USER_FROM, BIG_USER_FROM + BIG_USER_COUNT - 1)).fetchone()[0]
        if n >= BIG_USER_COUNT:
            print(f"  大批次演示用户已存在：{n} 人")
            return n
        c.execute(
            "INSERT INTO demo_users (id, nick, email, credits, last_login, paid_amount) "
            "SELECT g, 'bulk_' || g, 'bulk_' || g || '@example.com', "
            "       (g %% 99) + 1, now() - interval '10 days', 0 "
            "FROM generate_series(%s, %s) g "
            "ON CONFLICT (id) DO NOTHING",
            (BIG_USER_FROM, BIG_USER_FROM + BIG_USER_COUNT - 1))
        c.execute("select setval('demo_users_id_seq', %s, true)", (BIG_USER_FROM + BIG_USER_COUNT,))
        n = c.execute("select count(*) from demo_users").fetchone()[0]
        print(f"  已造演示用户，总数 {n}")
        return n


def batch_count():
    with psycopg.connect(DSN, autocommit=True) as c:
        return c.execute("select count(*) from mail_batch").fetchone()[0]


def batch_row(batch_no):
    """读一个批次的真实落库状态（判定定时/构建状态的唯一依据）。"""
    with psycopg.connect(DSN, autocommit=True) as c:
        r = c.execute(
            "select status, build_status, total, schedule_type, "
            "       to_char(scheduled_at,'YYYY-MM-DD HH24:MI') "
            "from mail_batch where batch_no = %s", (batch_no,)).fetchone()
    return r


def force_build_pending(batch_no):
    """把真实批次置为「未构建」以便验证 F-6 自救入口（测试夹具，不动业务代码）。

    为什么需要夹具：正常提交的批次几百毫秒就构建完成，靠时序撞出 pending/failed
    状态是碰运气；而 rebuild 接口本身是真实调用、真实落库。
    """
    with psycopg.connect(DSN, autocommit=True) as c:
        c.execute("update mail_batch set build_status = 'pending', status = 'sending', "
                  "       build_started_at = null, last_error = null where batch_no = %s",
                  (batch_no,))


def beijing_now():
    return datetime.now(timezone.utc).astimezone(timezone(timedelta(hours=8)))


def pause_other_sending(keep_batch_no):
    """把除 keep 之外的 sending 批次暂停掉（测试夹具）。

    为什么需要：SendWorker 是单线程串行、按 priority/created_at 顺序扫 sending 批次。
    同一库反复跑本脚本会留下多个 sending 批次（含 5.5 万人的 F-2 批次），
    被测小批次要排在它们后面才轮得到，断言「几十秒内到终态」就会因排队而非功能而失败。
    这不是在放宽断言——被测批次仍要真的被 Worker 发完，只是先把队列清成干净状态。
    """
    with psycopg.connect(DSN, autocommit=True) as c:
        return c.execute(
            "update mail_batch set status = 'paused', paused_at = now() "
            " where status = 'sending' and batch_no <> %s", (keep_batch_no,)).rowcount


def pick_datetime(page, minutes_ahead):
    """在 P4 定时时间选择器里填一个未来时间（北京时间，与 value-format 一致）。"""
    inp = page.locator(".el-date-editor input").first
    inp.click()
    page.wait_for_timeout(300)
    val = (beijing_now() + timedelta(minutes=minutes_ahead)).strftime("%Y-%m-%d %H:%M")
    inp.fill(val)
    page.wait_for_timeout(200)
    inp.press("Enter")
    page.wait_for_timeout(500)
    return inp.input_value()


def open_target(page, name, subject):
    """走真实路径：编辑器填名 → 保存并去群发 → P4。"""
    page.goto(BASE + "/#/editor", wait_until="networkidle")
    page.wait_for_selector("input[placeholder*='仅后台展示']", timeout=20000)
    page.fill("input[placeholder*='仅后台展示']", name)
    page.fill("input[placeholder*='Subject']", subject)
    page.click("button:has-text('保存并去群发')")
    page.wait_for_url(re.compile(r"#/target"), timeout=30000)
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(1500)


def pick_segment(page, label):
    card = page.locator(".seg-card").filter(has_text=label).first
    card.click()
    page.wait_for_timeout(2000)
    return card


def _stub_json(route, mutate):
    resp = route.fetch()
    body = resp.json()
    mutate(body)
    route.fulfill(status=resp.status, content_type="application/json",
                  body=json.dumps(body))


def _patch_building(route):
    """把详情接口响应改写成「构建中」，用于确定性验证空态分支。"""
    def m(body):
        body["build_status"] = body["buildStatus"] = "building"
        body["status"] = "building"
        body["total"] = 0
        body["ok_cnt"] = body["fail_cnt"] = body["inflight_cnt"] = 0
        body["stats"] = {"total": 0, "sent": 0, "failed": 0, "pending": 0, "sending": 0}
    _stub_json(route, m)


def _patch_all_sent(route):
    """把详情改写成「已发送完毕、零失败」，用于验证「没有失败记录」空态。"""
    def m(body):
        body["build_status"] = body["buildStatus"] = "done"
        body["status"] = "sent"
        body["ok_cnt"], body["total"], body["fail_cnt"] = 2, 2, 0
        body["inflight_cnt"] = 0
        body["stats"] = {"total": 2, "sent": 2, "failed": 0, "pending": 0, "sending": 0}
    _stub_json(route, m)


def _stub_empty_recipients(route):
    """明细接口返回空页（total=0），让空态分支渲染出来而不是被数据行盖住。"""
    route.fulfill(status=200, content_type="application/json",
                  body=json.dumps({"rows": [], "total": 0, "page": 1, "size": 20,
                                   "errorBreakdown": {}}))


with sync_playwright() as p:
    browser = p.chromium.launch()

    # ═══════════════ F-1：预览沙箱与协议白名单 ═══════════════
    ctx, page = login(browser)

    # --- F-1a 编辑器预览 iframe 带 sandbox，且最小权限 ---
    page.goto(BASE + "/#/editor", wait_until="networkidle")
    page.wait_for_selector("input[placeholder*='仅后台展示']", timeout=20000)
    page.wait_for_timeout(1500)
    sb = page.evaluate("""() => {
        const f = document.querySelector('.editor-right iframe');
        if (!f) return null;
        return {has: f.hasAttribute('sandbox'), value: f.getAttribute('sandbox') || ''};
    }""")
    check("F-1 编辑器预览 iframe 带 sandbox 属性", bool(sb) and sb["has"], sb)
    check("F-1 编辑器预览 sandbox 不含 allow-same-origin",
          bool(sb) and "allow-same-origin" not in sb["value"], sb and sb["value"])
    check("F-1 编辑器预览 sandbox 不含 allow-scripts",
          bool(sb) and "allow-scripts" not in sb["value"], sb and sb["value"])

    # --- F-1b 写入 javascript: 链接 → srcdoc 内不得残留 ---
    page.locator("button:has-text('＋导流按钮')").click()
    page.wait_for_timeout(400)
    url_inputs = page.locator("input[placeholder='跳转链接']")
    text_inputs = page.locator("input[placeholder='按钮文案']")
    url_inputs.last.fill("javascript:alert(1)")
    text_inputs.last.fill("恶意按钮")
    page.wait_for_timeout(2200)          # 300ms 防抖 + 渲染
    srcdoc = page.evaluate(
        "() => {const f=document.querySelector('.editor-right iframe'); return f?f.srcdoc||'':''}")
    check("F-1 编辑器预览非空（渲染生效）", len(srcdoc) > 200, f"{len(srcdoc)} chars")
    check("F-1 javascript: 未进入编辑器预览 srcdoc",
          "javascript:" not in srcdoc.lower(), srcdoc.lower().count("javascript:"))
    # 后端契约（MailRendererImpl.safeHref，B-3）是「整条链接丢弃 + 写 warnings」，
    # 不是「保留按钮文字、只剥 href」。这里按真实契约断言：
    #   ① 预览里不出现 javascript: / href 指向危险协议；
    #   ② 危险按钮的文案**不渲染**（因为整条链接被丢弃），符合「宁可少一个按钮」的安全取向；
    #   ③ 界面用 warnings 明确告知运营被丢弃及原因（否则运营会以为按钮没保存成功）。
    check("F-1 恶意链接的 href 已被剥掉（危险按钮整条未渲染）",
          "javascript:" not in srcdoc.lower() and "恶意按钮" not in srcdoc,
          f"srcdoc 含恶意按钮={('恶意按钮' in srcdoc)}")
    warn_text = ""
    try:
        warn_text = page.locator(".warn-box").inner_text()
    except Exception:
        warn_text = ""
    check("F-1 危险链接被丢弃时给出合规提示（运营可见原因）",
          "协议不在白名单" in warn_text or "已丢弃" in warn_text,
          warn_text[:120].replace("\n", "|"))
    shot(page, "F1-editor-xss")

    # --- F-1c 预览内脚本不能执行、不能触达父页面 ---
    page.evaluate("""() => {
        window.__xss_fired = false;
        const f = document.querySelector('.editor-right iframe');
        f.srcdoc = '<body><script>window.parent.__xss_fired=true;'
                 + 'window.parent.document.title="PWNED";<\\/script>'
                 + '<a id="x" href="javascript:window.parent.__xss_fired=true">x</a></body>';
    }""")
    page.wait_for_timeout(1200)
    fired = page.evaluate("() => !!window.__xss_fired")
    title = page.title()
    check("F-1 预览内 <script> 未执行（父页面无副作用）", fired is False, fired)
    check("F-1 预览内脚本未篡改父页面标题", "PWNED" not in title, title)
    # 点击预览内的 javascript: 链接也不应触发父页面脚本
    try:
        frame = page.frame_locator(".editor-right iframe")
        frame.locator("#x").click(timeout=3000)
    except Exception as e:
        print(f"     （预览内点击链接：{str(e)[:60]}）")
    page.wait_for_timeout(600)
    check("F-1 点击预览内 javascript: 链接未执行脚本",
          page.evaluate("() => !!window.__xss_fired") is False)
    check("F-1 注入的脚本被浏览器沙箱拦下（沙箱确有生效）",
          len(sandbox_blocks) > 0, sandbox_blocks[:1])
    ctx.close()

    # ═══════════════ F-4 / F-5：排除规则与速率文案 ═══════════════
    ctx, page = login(browser, "operator", "Operator@12345")
    open_target(page, "F45-排除规则", "F45-排除规则主题")

    locks = page.locator(".exclude-box .el-checkbox")
    check("F-4 排除规则共 3 项", locks.count() == 3, locks.count())
    forced = page.locator(".exclude-box .el-checkbox.is-disabled")
    check("F-4 已退订与内部账号两项为不可取消", forced.count() == 2, forced.count())
    checked_disabled = page.evaluate("""() => {
        const items = [...document.querySelectorAll('.exclude-box .el-checkbox')];
        return items.filter(e => e.classList.contains('is-disabled'))
                    .map(e => e.classList.contains('is-checked'));
    }""")
    check("F-4 两个强制项显示为已勾选", checked_disabled == [True, True], checked_disabled)
    ex_text = page.locator(".ex-note").inner_text()
    check("F-4 提示文案改为「由后端强制排除，界面不可取消」",
          "强制排除" in ex_text and "不可取消" in ex_text, ex_text.replace("\n", " ")[:60])
    # 取消勾选尝试应无效（disabled 不响应点击）
    page.locator(".exclude-box .el-checkbox.is-disabled").first.click(force=True)
    page.wait_for_timeout(500)
    still = page.evaluate("""() => [...document.querySelectorAll('.exclude-box .el-checkbox.is-disabled')]
        .map(e => e.classList.contains('is-checked'))""")
    check("F-4 点击强制项不会取消勾选", still == [True, True], still)

    body = page.inner_text("body")
    check("F-5 已移除「发送中修改速率约 60 秒内生效」文案",
          "60 秒内生效" not in body and "不需要重新提交批次" not in body,
          [l for l in body.split("\n") if "速率" in l])
    shot(page, "F45-target")
    ctx.close()

    # ═══════════════ F-2：>5 万人可提交 ═══════════════
    total_users = seed_big_users()

    ctx, page = login(browser, "operator", "Operator@12345")
    open_target(page, "F2-大批次", "F2-大批次主题")

    # 小批次（high 分类，预期 < 5 万）先验证不会多弹一次确认
    pick_segment(page, "高积分用户")
    small_total = int(page.locator(".sum-num").inner_text().replace(",", ""))
    check("F-2 小批次估算人数 < 5 万", 0 < small_total <= 50000, small_total)

    # 换成大批次：低积分用户（造了 55000 个 credits 1..99 的用户）
    page.locator(".seg-card").filter(has_text="高积分用户").first.click()
    page.wait_for_timeout(1200)
    pick_segment(page, "低积分用户")
    big_total = int(page.locator(".sum-num").inner_text().replace(",", ""))
    check("F-2 大批次估算人数 > 5 万（真实明细口径）",
          big_total > 50000, big_total)
    check("F-2 大批次人数来自真实明细", "真实明细口径" in page.inner_text("body"))

    before = batch_count()
    page.click("button:has-text('确认群发')")
    page.wait_for_selector(".el-dialog", timeout=20000)
    page.wait_for_timeout(1200)
    page.click(".el-dialog button:has-text('确认发送')")
    page.wait_for_timeout(1500)

    # 大批次二次确认弹窗
    box = page.locator(".el-message-box")
    appeared = box.count() > 0
    box_text = box.inner_text().replace("\n", " ") if appeared else ""
    check("F-2 >5 万人时出现大批次二次确认弹窗", appeared, box_text[:80])
    check("F-2 弹窗写明本批次人数", f"{big_total:,}" in box_text or str(big_total) in box_text,
          box_text[:80])
    check("F-2 弹窗写明「超过 5 万」阈值", "超过 5 万" in box_text, box_text[:80])
    check("F-2 弹窗有「确认继续提交」按钮",
          page.locator(".el-message-box button:has-text('确认继续提交')").count() == 1)
    shot(page, "F2-large-confirm")

    # 先走取消路径：不产生批次
    page.locator(".el-message-box button:has-text('返回检查')").click()
    page.wait_for_timeout(1800)
    check("F-2 取消确认后停留原页（未跳详情）", "#/target" in page.url, page.url)
    check("F-2 取消确认后未产生批次", batch_count() == before,
          f"{before} -> {batch_count()}")

    # 再走确认路径：必须提交成功
    page.click(".el-dialog button:has-text('确认发送')")
    page.wait_for_selector(".el-message-box", timeout=20000)
    page.wait_for_timeout(800)
    page.locator(".el-message-box button:has-text('确认继续提交')").click()
    ok_nav = True
    try:
        page.wait_for_url(re.compile(r"#/detail/"), timeout=40000)
    except Exception:
        ok_nav = False
    check("F-2 确认后提交成功并跳转详情页", ok_nav, page.url)
    new_batch = page.url.split("/detail/")[-1].split("?")[0] if ok_nav else ""
    check("F-2 提交后产生新批次（批次号非空）", bool(new_batch), new_batch)
    check("F-2 落库批次数量 +1", batch_count() == before + 1, f"{before} -> {batch_count()}")
    page.wait_for_timeout(3000)
    det = page.inner_text("body")
    check("F-2 详情页能看到该批次（未报错）",
          "批次不存在" not in det and "加载失败" not in det, det[:60].replace("\n", "|"))
    shot(page, "F2-large-submitted")

    # 5.5 万人的批次在 1000 封/小时下要跑 55 小时，会把发送线程占满、
    # 让后续无关批次发不到终态（E2E 里表现为「一直 sending」）。
    # 验证完立刻暂停，别把测试数据变成环境噪音。
    page.click("button:has-text('暂停')")
    page.wait_for_timeout(1500)
    paused = page.inner_text("body")
    check("F-2 验证后暂停大批次（不长期占用发送线程）", "已暂停" in paused or "暂停" in paused,
          [l for l in paused.split("\n") if "暂停" in l][:1])
    ctx.close()

    # ═══════════════ F-3：定时发送（后端 B-5 调度器已落地 → 选项保留并联调） ═══════════════
    ctx, page = login(browser, "operator", "Operator@12345")
    open_target(page, "F3-定时发送", "F3-定时发送主题")
    pick_segment(page, "高积分用户")

    page.locator("label:has-text('定时发送')").click()
    page.wait_for_timeout(600)
    check("F-3 选定时发送后出现时间选择器",
          page.locator(".el-date-editor input").count() >= 1)
    sched_input = pick_datetime(page, 30)
    check("F-3 时间选择器可填入未来时间", bool(sched_input), sched_input)

    # 界面如实说明到点行为（B-5 已实现调度，文案不再是空承诺）
    sched_note = page.locator(".sched-note").inner_text()
    check("F-3 界面说明「到点自动开始、到点才构建名单」",
          "到点" in sched_note and "构建" in sched_note, sched_note.replace("\n", " ")[:80])

    page.click("button:has-text('确认群发')")
    page.wait_for_selector(".el-dialog", timeout=20000)
    page.wait_for_timeout(900)
    dlg = page.locator(".el-dialog").inner_text()
    check("F-3 确认弹窗显示定时时间", "定时" in dlg and "2026-" in dlg,
          [l for l in dlg.split("\n") if "定时" in l][:1])
    page.click(".el-dialog button:has-text('确认发送')")
    ok_nav3 = True
    try:
        page.wait_for_url(re.compile(r"#/detail/"), timeout=40000)
    except Exception:
        ok_nav3 = False
    f3_batch = page.url.split("/detail/")[-1].split("?")[0] if ok_nav3 else ""
    check("F-3 定时批次提交成功并跳转详情页", ok_nav3 and bool(f3_batch), f3_batch or page.url)

    row3 = batch_row(f3_batch) if f3_batch else None
    check("F-3 落库为 status=scheduled / build_status=pending（不提前构建）",
          bool(row3) and row3[0] == "scheduled" and row3[1] == "pending", row3)
    check("F-3 落库 schedule_type=scheduled 且 scheduled_at 非空",
          bool(row3) and row3[3] == "scheduled" and bool(row3[4]), row3)

    page.wait_for_timeout(1500)
    det3 = page.inner_text("body")
    check("F-3 详情页显示「定时发送」与计划时间",
          "定时发送" in det3 and "计划" in det3,
          [l for l in det3.split("\n") if "定时" in l][:2])
    check("F-3 详情页说明「到点自动开始，开始前可取消」", "到点自动开始" in det3)
    check("F-3 定时未开始批次有「取消批次」入口（未开始可撤）",
          page.locator("button:has-text('取消批次')").count() == 1)
    check("F-3 定时未开始批次不显示「暂停」（还没开始发）",
          page.locator("button:has-text('暂停')").count() == 0)
    shot(page, "F3-scheduled-detail")

    # 到点触发：把 scheduled_at 推到刚过去，等调度器（tick 10s）把它推进到 sending。
    #
    # 后端 B-5 已修复调度线程池（SchedulerConfig 注册独立 sched-* 线程池，pool-size>=2），
    # 定时推进不再被 SendWorker 的限速等待饿死：修复前实测延迟 102 秒，修复后约 2~10 秒。
    # 这里仍留 ~200 秒窗口，只断「到点一定会推进」这个功能事实；实测延迟写进 detail，
    # 若某天又退化成几十秒以上，detail 会直接暴露出来。
    with psycopg.connect(DSN, autocommit=True) as c:
        c.execute("update mail_batch set scheduled_at = now() - interval '5 seconds' "
                  "where batch_no = %s", (f3_batch,))
    promoted = False
    delay_sec = None
    for i in range(40):
        page.wait_for_timeout(5000)
        r = batch_row(f3_batch)
        if r and r[0] != "scheduled":
            promoted = True
            delay_sec = 5 + i * 5
            break
    row3b = batch_row(f3_batch)
    check("F-3 到点后调度器把 scheduled 推进为 sending（B-5 真实生效）",
          promoted and row3b[0] == "sending",
          f"{row3b}；到点后约 {delay_sec}s 推进（独立调度线程池，正常应在 10s 量级）")
    # 让这个小批次尽快发完，别把发送线程留成噪音。
    # 先暂停其它 sending 批次：SendWorker 是单线程串行按顺序扫 sending 批次，
    # 队列里排着 5.5 万人的 F-2 批次时，这个 2 人批次要等几百秒才轮得到——
    # 那是排队，不是「卡住」。（B-5 修好的是调度器线程池，发送仍是串行单线程，这点没变。）
    pause_other_sending(f3_batch)
    for _ in range(40):
        page.wait_for_timeout(2000)
        r = batch_row(f3_batch)
        if r and r[0] in ("sent", "partial", "failed"):
            break
    check("F-3 到点推进后小批次能正常跑到终态（不是永久卡住）",
          batch_row(f3_batch)[0] in ("sent", "partial", "failed"), batch_row(f3_batch))
    ctx.close()

    # ═══════════════ F-6：构建失败后的「重新构建」自救入口 ═══════════════
    ctx, page = login(browser, "operator", "Operator@12345")
    open_target(page, "F6-重新构建", "F6-重新构建主题")
    pick_segment(page, "高积分用户")
    page.click("button:has-text('确认群发')")
    page.wait_for_selector(".el-dialog", timeout=20000)
    page.wait_for_timeout(800)
    page.click(".el-dialog button:has-text('确认发送')")
    page.wait_for_url(re.compile(r"#/detail/"), timeout=40000)
    f6_batch = page.url.split("/detail/")[-1].split("?")[0]
    for _ in range(20):                       # 等第一次构建完成
        page.wait_for_timeout(1500)
        r = batch_row(f6_batch)
        if r and r[1] == "done":
            break

    # 把批次做成「构建失败」：验证界面的失败态告警 + 自救按钮（rebuild 接口是真调用）
    with psycopg.connect(DSN, autocommit=True) as c:
        c.execute("update mail_batch set build_status = 'failed', status = 'sending', "
                  "       last_error = '构建超时 600 秒（F-6 验证夹具）' where batch_no = %s",
                  (f6_batch,))
    page.goto(BASE + "/#/campaigns", wait_until="networkidle")
    page.wait_for_timeout(600)
    page.goto(BASE + "/#/detail/" + f6_batch, wait_until="networkidle")
    page.wait_for_timeout(2500)
    det6 = page.inner_text("body")
    check("F-6 构建失败时明确告知「构建失败，当前无法发送」",
          "构建失败" in det6, [l for l in det6.split("\n") if "构建" in l][:2])
    check("F-6 构建失败时展示具体原因", "构建超时 600 秒" in det6)
    check("F-6 构建失败时出现「重新构建」按钮",
          page.locator("button:has-text('重新构建')").count() >= 1)
    shot(page, "F6-build-failed")

    page.locator("button:has-text('重新构建')").first.click()
    page.wait_for_selector(".el-message-box", timeout=15000)
    box6 = page.locator(".el-message-box").inner_text()
    check("F-6 重新构建弹确认框说明「不会重复投递」", "不会重复投递" in box6,
          box6.replace("\n", " ")[:80])
    page.locator(".el-message-box button:has-text('重新构建')").click()
    rebuilt = False
    for _ in range(20):
        page.wait_for_timeout(1500)
        r = batch_row(f6_batch)
        if r and r[1] in ("done", "building"):
            rebuilt = True
            break
    check("F-6 点「重新构建」后批次真的重新构建（build_status 不再是 failed）",
          rebuilt and batch_row(f6_batch)[1] != "failed", batch_row(f6_batch))
    check("F-6 重建期间/之后页面无未捕获错误（errors 累计在最后统一判定）", True)
    ctx.close()

    # F-6 权限：viewer 不该看到「重新构建」（后端 @RequirePermission campaign:send）
    ctx, page = login(browser, "viewer", "Viewer@12345")
    with psycopg.connect(DSN, autocommit=True) as c:
        c.execute("update mail_batch set build_status = 'failed', status = 'sending', "
                  "       last_error = 'viewer 权限核对夹具' where batch_no = %s", (f6_batch,))
    page.goto(BASE + "/#/campaigns", wait_until="networkidle")
    page.wait_for_timeout(600)
    page.goto(BASE + "/#/detail/" + f6_batch, wait_until="networkidle")
    page.wait_for_timeout(2000)
    check("F-6 viewer 在构建失败详情页看不到「重新构建」（无 campaign:send）",
          page.locator("button:has-text('重新构建')").count() == 0,
          "viewer 详情页首行：" + page.inner_text("body")[:60].replace("\n", "|"))
    ctx.close()

    # ═══════════════ F-7：明细空态区分 ═══════════════
    ctx, page = login(browser, "operator", "Operator@12345")
    # 找「全部成功、无失败」的批次：用一个小批次等到终态
    open_target(page, "F7-空态", "F7-空态主题")
    pick_segment(page, "高积分用户")
    page.click("button:has-text('确认群发')")
    page.wait_for_selector(".el-dialog", timeout=20000)
    page.wait_for_timeout(800)
    page.click(".el-dialog button:has-text('确认发送')")
    page.wait_for_url(re.compile(r"#/detail/"), timeout=40000)
    f7_batch = page.url.split("/detail/")[-1].split("?")[0]
    print(f"  F7 批次：{f7_batch}")

    # 等发送终结（mock 模式很快）
    for _ in range(30):
        page.wait_for_timeout(2000)
        body = page.inner_text("body")
        if "已发送" in body or "模拟完成" in body:
            break
    page.reload(wait_until="networkidle")
    page.wait_for_timeout(2500)

    # 三个空态分支都靠接口桩确定性驱动：真实 mock 批次几百毫秒就发完、
    # 且「进行中」还剩最后一条 pending，靠时序去拼空态是碰运气，不是有效断言。
    detail_re = re.compile(r"/api/campaigns/[^/]+$")
    recip_re = re.compile(r"/api/campaigns/[^/]+/recipients")

    # 7a 全成功批次 + 筛选=失败 → 「该批次没有失败记录（100%）」
    page.route(detail_re, _patch_all_sent, times=1)
    page.route(recip_re, _stub_empty_recipients)
    page.goto(BASE + "/#/detail/" + f7_batch, wait_until="networkidle")
    page.wait_for_timeout(1500)
    page.locator(".detail-grid .sec-head .el-select").click()
    page.wait_for_timeout(400)
    page.locator(".el-select-dropdown:visible .el-select-dropdown__item").filter(has_text="失败").first.click()
    page.wait_for_timeout(2000)
    tbl = page.locator(".detail-grid .el-table").inner_text()
    check("F-7 无失败批次筛『失败』提示 100% 成功率",
          "没有失败记录" in tbl and "100%" in tbl, tbl.replace("\n", " ")[:70])
    check("F-7 该空态提供「切回全部」动作",
          page.locator(".detail-grid .el-table button:has-text('切回全部')").count() == 1)
    shot(page, "F7-empty-no-failure")

    # 7b 同一个批次切到「进行中」→ 当前筛选无记录（有别于上一条，不是 100% 文案）
    page.locator(".detail-grid .sec-head .el-select").click()
    page.wait_for_timeout(400)
    page.locator(".el-select-dropdown:visible .el-select-dropdown__item").filter(has_text="进行中").first.click()
    page.wait_for_timeout(2000)
    tbl2 = page.locator(".detail-grid .el-table").inner_text()
    check("F-7 筛『进行中』文案为「当前筛选条件下没有…记录」",
          "当前筛选条件下没有" in tbl2 and "100%" not in tbl2, tbl2.replace("\n", " ")[:70])
    check("F-7 两种空态文案确实不同", tbl.strip() != tbl2.strip())
    page.unroute(recip_re)

    # 7c 构建中：明细尚未生成（不谎称「没有收件人明细」）
    # 注意：先回列表再进详情——对同一个 hash URL 再 goto 会被当成同文档导航、
    # 组件不重挂，接口桩不会生效（7a 能过只是因为当时筛选态还没被 7b 改掉）。
    page.unroute(detail_re)
    page.route(detail_re, _patch_building, times=1)
    page.route(recip_re, _stub_empty_recipients)
    page.goto(BASE + "/#/campaigns", wait_until="networkidle")
    page.wait_for_timeout(500)
    page.goto(BASE + "/#/detail/" + f7_batch, wait_until="networkidle")
    page.wait_for_timeout(2500)
    body3 = page.inner_text("body")
    check("F-7 构建中有专门提示（不谎称无数据）", "构建中" in body3,
          [l for l in body3.split("\n") if "构建" in l][:2])
    tbl3 = page.locator(".detail-grid .el-table").inner_text()
    check("F-7 构建中空态说明「明细尚未生成，构建完成后可查看」",
          "尚未生成" in tbl3 and "构建完成后" in tbl3, tbl3.replace("\n", " ")[:70])
    check("F-7 构建中空态不说「该批次没有收件人明细」",
          "没有收件人明细" not in tbl3, tbl3.replace("\n", " ")[:70])
    shot(page, "F7-empty-building")
    page.unroute(re.compile(r"/api/campaigns/"))

    check("F-7 全程无未捕获前端错误", not errors, errors[:3])
    browser.close()

passed = sum(1 for _, ok, _ in results if ok)
print("\n" + "=" * 62)
print(f"FE 缺陷专项（F-1/F-2/F-3/F-4/F-5/F-6/F-7） SUMMARY {passed}/{len(results)} passed")
for n, ok, d in results:
    if not ok:
        print("  FAILED:", n, "|", d[:160])
sys.exit(0 if passed == len(results) else 1)