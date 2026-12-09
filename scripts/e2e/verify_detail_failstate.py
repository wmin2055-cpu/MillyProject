"""P5 明细失败态专项验证（真实 jar，请求级故障注入）。

覆盖（设计走查复核项）：
- 明细接口 500：错误条出现 / 透出后端 message / 有「重试」/ 页面不清空 / 不白屏
- 点「重试」：请求恢复 200 / 错误条消失 / 表格恢复数据 / 筛选条件保持
- 失败统计卡入口（S3）：有「查看明细 ›」/ 点后筛选切 failed / 只剩失败行
- 空态区分：拉取失败时绝不显示"本批次暂无失败记录"

用法：
  python scripts/e2e/verify_detail_failstate.py [BASE_URL]
依赖：/opt/data/.venv（playwright），浏览器在 /opt/data/pw-browsers
（设置 PLAYWRIGHT_BROWSERS_PATH 指向该目录）
"""
import os
import re
import sys

from playwright.sync_api import sync_playwright

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8090"
SHOT_DIR = "/tmp/mailops-shots"
os.makedirs(SHOT_DIR, exist_ok=True)

# 需要"全部/失败"切换可观察的批次：B20261119-01（500 收件人 / 25 失败行）
# 该批次由 schema.sql 种子数据提供；若库被并行任务重建而缺失，可改传任意有失败行的批次号。
BATCH = "B20261119-01"

RCP = re.compile(r"/api/campaigns/[^/]+/recipients")

results = []
errors = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (("  " + str(detail)) if detail else ""))


def rows(page):
    return page.locator(".detail-grid .el-table__body tr").count()


def sel_label(page):
    return page.locator(".detail-grid .sec-head .el-select").inner_text().strip()


def open_batch(page, batch):
    """硬切批次：goto + reload，确保真的重新拉这个批次的数据。"""
    page.goto(f"{BASE}/#/detail/{batch}", wait_until="domcontentloaded")
    page.reload(wait_until="networkidle")
    page.wait_for_timeout(1200)


with sync_playwright() as p:
    browser = p.chromium.launch()
    ctx = browser.new_context(viewport={"width": 1440, "height": 900})
    page = ctx.new_page()
    page.on("pageerror", lambda e: errors.append("PAGEERROR " + str(e)[:200]))
    page.on("console", lambda m: errors.append(m.text[:200]) if m.type == "error"
            and "Failed to load resource" not in m.text else None)

    page.goto(BASE + "/#/login", wait_until="networkidle")
    page.fill("input[placeholder*='账号']", "admin")
    page.fill("input[type='password']", "Admin@12345")
    page.click("button:has-text('登录')")
    page.wait_for_url(re.compile(r"#/campaigns"), timeout=20000)
    page.wait_for_timeout(600)

    # ---------- 基线 ----------
    open_batch(page, BATCH)
    check("基线：明细表有数据", rows(page) > 0, rows(page))
    check("基线：初始筛选为『全部』", sel_label(page) in ("", "全部"), repr(sel_label(page)))
    base_rows = rows(page)

    # ---------- 1. 注入 500 ----------
    def handler_500(route):
        route.fulfill(status=500, content_type="application/json",
                      body='{"code":"INTERNAL","message":"模拟故障：发送队列查询超时","traceId":"TRACE-TEST-1"}')

    page.route(RCP, handler_500)
    page.locator(".detail-grid .sec-head .el-select").click()
    page.wait_for_timeout(400)
    page.locator(".el-select-dropdown:visible .el-select-dropdown__item").filter(has_text="失败").first.click()
    page.wait_for_timeout(1800)

    alert = page.locator(".detail-grid .el-alert")
    check("明细 500 时出现错误提示条", alert.count() == 1, alert.count())
    txt = alert.inner_text() if alert.count() else ""
    check("提示条透出后端 message（不吞错）", "模拟故障" in txt, txt.replace("\n", " ")[:60])
    check("提示条带『重试』入口", "重试" in txt)
    check("明细失败不清空页面：统计卡仍在", page.locator(".stat-card").count() >= 4,
          page.locator(".stat-card").count())
    check("明细失败不白屏：仍有标题与筛选框",
          "收件人明细" in page.locator(".detail-grid").inner_text()
          and page.locator(".detail-grid .sec-head .el-select").count() == 1)
    table_txt = page.locator(".detail-grid .el-table").inner_text()
    check("空态文案不误报『暂无失败记录』",
          "暂无失败" not in table_txt and "明细加载失败" in table_txt,
          [l for l in table_txt.split("\n") if "暂无" in l or "加载失败" in l])
    page.screenshot(path=os.path.join(SHOT_DIR, "P5-明细加载失败态.png"), full_page=True)

    # ---------- 2. 点『重试』：放开拦截后恢复 ----------
    page.unroute(RCP)
    with page.expect_response(RCP) as rr:
        page.click(".detail-grid .el-alert button:has-text('重试')")
    page.wait_for_timeout(1200)
    check("重试请求返回 200", rr.value.status == 200, rr.value.status)
    check("点『重试』后错误条消失", page.locator(".detail-grid .el-alert").count() == 0)
    check("重试后明细表恢复数据（失败筛选为全部的子集）",
          0 < rows(page) <= base_rows, f"{rows(page)} / 全部 {base_rows}")
    check("重试后筛选条件保持", sel_label(page) == "失败", repr(sel_label(page)))

    # ---------- 3. 失败统计卡入口（S3） ----------
    open_batch(page, BATCH)
    check("重新进入后筛选回到『全部』", sel_label(page) in ("", "全部"), repr(sel_label(page)))
    fail_card = page.locator(".stat-card").nth(2)
    check("『失败』卡有明细入口文案", "查看明细" in fail_card.inner_text(),
          fail_card.inner_text().replace("\n", " "))
    fail_card.click()
    page.wait_for_timeout(1800)
    check("点『失败』卡后筛选切到『失败』", sel_label(page) == "失败", repr(sel_label(page)))
    check("失败筛选后表格只剩失败行", rows(page) > 0 and rows(page) <= base_rows, rows(page))
    page.screenshot(path=os.path.join(SHOT_DIR, "P5-失败明细-筛选失败.png"), full_page=True)

    # ---------- 4. 空态文案：进行中筛选下不误报失败 ----------
    page.locator(".detail-grid .sec-head .el-select").click()
    page.wait_for_timeout(400)
    page.locator(".el-select-dropdown:visible .el-select-dropdown__item").filter(has_text="进行中").first.click()
    page.wait_for_timeout(1500)
    empty = page.locator(".detail-grid .el-table").inner_text()
    check("进行中筛选空态为『暂无收件人明细』而非失败文案",
          "暂无收件人明细" in empty and "暂无失败" not in empty,
          [l for l in empty.split("\n") if "暂无" in l])

    check("无未捕获前端错误", not errors, errors[:3])
    browser.close()

passed = sum(1 for _, ok, _ in results if ok)
print("\n" + "=" * 62)
print(f"明细失败态/重试/入口 SUMMARY {passed}/{len(results)} passed")
for n, ok, d in results:
    if not ok:
        print("  FAILED:", n, d)
if passed != len(results):
    sys.exit(1)
