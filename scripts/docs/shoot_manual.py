"""运营手册配图：从真实运行实例抓取全流程界面。

用法：
  PLAYWRIGHT_BROWSERS_PATH=/opt/data/pw-browsers \\
  /opt/data/.venv/bin/python scripts/docs/shoot_manual.py [BASE_URL] [批次号]

BASE_URL 默认 http://127.0.0.1:8103（须以 MAIL_ALLOW_DEMO_SOURCE=true 启动，
否则人数估算会被 fail-closed 拒绝，走到选人页会拿到 0 人）。
批次号可选；不给则从列表页第一行点「查看」进详情。
截图落在 docs/manual-shots/。
"""
import os
import sys

from playwright.sync_api import sync_playwright

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8103").rstrip("/")
BATCH = sys.argv[2] if len(sys.argv) > 2 else None
REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
OUT = os.path.join(REPO, "docs/manual-shots")
os.makedirs(OUT, exist_ok=True)


def shot(page, name, full=False):
    path = os.path.join(OUT, name)
    page.screenshot(path=path, full_page=full)
    print("saved", name, os.path.getsize(path) // 1024, "KB")


with sync_playwright() as p:
    browser = p.chromium.launch()
    ctx = browser.new_context(viewport={"width": 1440, "height": 950})
    page = ctx.new_page()
    page.on("dialog", lambda d: d.accept())

    # ---------- 1 登录页 ----------
    page.goto(BASE + "/#/login", wait_until="networkidle")
    page.wait_for_timeout(500)
    shot(page, "01-登录页.png")

    page.fill('input[placeholder="请输入账号"]', "admin")
    page.fill('input[placeholder="请输入密码"]', "Admin@12345")
    page.click('button:has-text("登录")')
    page.wait_for_timeout(2200)

    # ---------- 2 推广邮件列表 ----------
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(700)
    shot(page, "02-推广邮件列表.png")

    # ---------- 3 模板编辑器 ----------
    page.goto(BASE + "/#/editor", wait_until="networkidle")
    page.wait_for_timeout(1200)
    for label in ("＋文案模块", "＋导流按钮"):
        el = page.query_selector(f'button:has-text("{label}")')
        if el:
            el.click()
            page.wait_for_timeout(400)
    shot(page, "03-模板编辑器.png")
    page.evaluate("window.scrollTo(0, document.body.scrollHeight - 1400)")
    page.wait_for_timeout(500)
    shot(page, "04-模板编辑器-加模块区.png")

    # 填必填项：邮件名称是保存的硬约束，空值会挡在编辑器里
    page.evaluate("window.scrollTo(0, 0)")
    page.wait_for_timeout(300)
    page.fill('input[placeholder="仅后台展示，不进邮件正文"]', "运营手册-示例促销邮件")
    page.fill('input[placeholder="收件箱列表展示的 Subject，不进正文"]', "双十二专属福利，积分当钱花")
    txt = page.query_selector("textarea")
    if txt:
        txt.fill("年度会员回馈，积分 5 折兑换，仅限本周。")
    page.wait_for_timeout(400)

    # ---------- 4 群发用户选择 ----------
    page.click('button:has-text("保存并去群发")')
    page.wait_for_timeout(2500)
    print("target url:", page.url)
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(800)
    shot(page, "05-群发用户选择.png", full=True)

    card = page.query_selector(".seg-card")
    if card:
        card.click()
        page.wait_for_timeout(1800)
    page.evaluate("window.scrollTo(0, document.body.scrollHeight)")
    page.wait_for_timeout(600)
    shot(page, "06-群发用户选择-底部汇总.png")

    btn = page.query_selector('button:has-text("确认群发")')
    if btn and btn.is_enabled():
        btn.click()
        page.wait_for_timeout(1200)
        shot(page, "07-确认弹窗.png")
    else:
        print("确认群发 按钮不可用，跳过确认弹窗（人数可能为 0）")

    # ---------- 5 用户分类管理 ----------
    page.goto(BASE + "/#/segments", wait_until="networkidle")
    page.wait_for_timeout(1500)
    shot(page, "08-用户分类管理.png")

    # ---------- 6 发送详情 ----------
    if BATCH:
        page.goto(BASE + f"/#/detail/{BATCH}")
    else:
        page.goto(BASE + "/#/campaigns", wait_until="networkidle")
        page.wait_for_timeout(1200)
        view = page.query_selector('button:has-text("查看")')
        if view:
            view.click()
    page.wait_for_timeout(3000)
    print("detail url:", page.url)
    shot(page, "09-发送详情.png", full=True)

    browser.close()
print("done")
