#!/usr/bin/env python3
"""给指定批次拍详情页与列表页截图（P1-1 卡死现场取证）。

用法：
  python scripts/e2e/shot_batch.py <BASE_URL> <BATCH_NO> [输出目录]
"""
import os
import sys

from playwright.sync_api import sync_playwright

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099").rstrip("/")
BN = sys.argv[2] if len(sys.argv) > 2 else ""
OUT = sys.argv[3] if len(sys.argv) > 3 else "/opt/data/mailops/docs/qa/failures"
os.environ.setdefault("PLAYWRIGHT_BROWSERS_PATH", "/opt/data/pw-browsers")
os.makedirs(OUT, exist_ok=True)

with sync_playwright() as p:
    b = p.chromium.launch()
    page = b.new_page(viewport={"width": 1440, "height": 900})
    page.goto(BASE + "/#/login", wait_until="networkidle")
    page.fill('input[type="text"], input[name="username"], input', "admin")
    page.fill('input[type="password"]', "Admin@12345")
    page.click('button:has-text("登录")')
    page.wait_for_timeout(2500)

    page.goto(f"{BASE}/#/detail/{BN}", wait_until="networkidle")
    page.wait_for_timeout(3000)
    d = os.path.join(OUT, f"P1-stuck-{BN}-detail.png")
    page.screenshot(path=d, full_page=True)
    body = page.inner_text("body")
    print(f"detail shot: {d}")
    for kw in ("收件人构建中", "构建中", "发送中", "批次不存在"):
        if kw in body:
            print(f"  含文案「{kw}」")

    page.goto(f"{BASE}/#/campaigns", wait_until="networkidle")
    page.wait_for_timeout(2500)
    l = os.path.join(OUT, f"P1-stuck-{BN}-list.png")
    page.screenshot(path=l, full_page=True)
    print(f"list shot:   {l}")
    b.close()
