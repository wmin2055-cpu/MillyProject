#!/usr/bin/env python3
"""独立复核报告中的关键缺陷（不依赖交付方 verify.sh 的口径）。

每条都建在自己的批次上，直接查库核对，输出可粘贴进报告的证据。

覆盖：
  V1  退订用户绕过（P1-2）：unsubscribed=true 用户在 excludeRules.unsubscribed
      两种取值下是否都会进明细
  V2  并发提交批次号冲突（P2-1）：20 并发，统计 HTTP 码与唯一批次号
  V3  超长字段（P2-2）：subject 300 / 模板名 200 的 HTTP 码
  V4  详情接口明文邮箱（P3-1）：picked_users 是否含完整地址
  V5  失败批次 last_error 可读性（P3-3）

用法：python scripts/e2e/verify_report_claims.py [BASE_URL] [DSN]
退出码 0 表示脚本本身跑通（不代表缺陷不存在）。
"""
import json
import random
import re
import subprocess
import sys
import threading
import time

import psycopg

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_qa"
COOKIE = "/tmp/verify-claims-cookie.txt"

BLOCKS = [
    {"type": "brand", "id": "b", "on": True, "order": 0,
     "brandName": "Milly Studio", "title": "t"},
    {"type": "footer", "id": "f", "on": True, "order": 99, "copyright": "c",
     "unsubscribeText": "退订", "privacyUrl": "https://example.com/privacy"},
]


def http(method, path, body=None, cookie=True, timeout=20):
    # 只读 cookie jar（-b），不写回（-c）：V2 是 20 线程并发，共写同一 jar 会互相覆盖。
    cmd = ["curl", "-s", "-m", str(timeout), "-w", "\n%{http_code}", "-X", method,
           BASE + path, "-H", "Content-Type: application/json"]
    if cookie:
        cmd += ["-b", COOKIE]
    if body is not None:
        cmd += ["--data-binary", "@-"]
    r = subprocess.run(cmd, input=json.dumps(body) if body is not None else None,
                       capture_output=True, text=True)
    out = r.stdout.rsplit("\n", 1)
    code = out[-1].strip()
    try:
        return code, json.loads(out[0]) if out[0].strip() else {}
    except Exception:
        return code, {"_raw": out[0][:400]}


def q(sql, args=()):
    with psycopg.connect(DSN) as c:
        return c.execute(sql, args).fetchone()


def login():
    # 注意：登录响应会 Set-Cookie，必须写 cookie jar，否则后续请求全部 401。
    # 这里不能用 cookie=False（那会把 -b/-c 一起省掉）。
    cmd = ["curl", "-s", "-m", "20", "-w", "\n%{http_code}", "-X", "POST",
           BASE + "/api/auth/login", "-H", "Content-Type: application/json",
           "-c", COOKIE, "-b", COOKIE, "--data-binary", "@-"]
    r = subprocess.run(cmd, input=json.dumps({"username": "admin", "password": "Admin@12345"}),
                       capture_output=True, text=True)
    return r.stdout.rsplit("\n", 1)[-1].strip()


def campaign(**over):
    body = {
        "name": "QA-CLAIM", "type": "营销转化", "subject": "缺陷复核",
        "sender": "M <no-reply@example.com>", "segments": ["high"],
        "excludeRules": {"unsubscribed": True, "internal": True},
        "scheduleType": "now", "rate": 10000, "priority": "normal",
        "blocks": BLOCKS, "confirmed": True,
    }
    body.update(over)
    return body


def wait_build(bn, timeout=30):
    bs = None
    r = None
    for _ in range(timeout):
        r = q("select build_status, coalesce(last_error,'') from mail_batch where batch_no=%s", (bn,))
        if r:
            bs = r[0]
            if bs in ("done", "failed"):
                return bs, r[1]
        time.sleep(1)
    return bs, (r[1] if r else "")


def v1_unsubscribed_bypass():
    print("\n── V1 退订用户绕过（P1-2）" + "─" * 40)
    # 造一个退订用户
    target = q("select id, email from demo_users where unsubscribed = false order by id limit 1")
    if not target:
        print("  跳过：无可用 demo 用户")
        return
    uid, email = target
    with psycopg.connect(DSN) as c:
        c.execute("update demo_users set unsubscribed = true where id = %s", (uid,))
        c.commit()
    print(f"  置 unsubscribed=true 的用户: id={uid} {email}")

    for flag in (True, False):
        # 关键：segments 必须为空，只留 pickedUsers=[退订用户]，
        # 否则「high」分类会带进别的用户，无法判定这 1 行到底是谁。
        code, resp = http("POST", "/api/campaigns",
                          campaign(name=f"QA-V1-{flag}", pickedUsers=[{"id": uid}],
                                   segments=[],
                                   excludeRules={"unsubscribed": flag, "internal": True}))
        bn = resp.get("batchNo") if isinstance(resp, dict) else None
        if not bn:
            print(f"  excludeRules.unsubscribed={flag}: 提交失败 {code} {resp}")
            continue
        bs, err = wait_build(bn)
        rows = q("""select count(*), coalesce(string_agg(distinct r.status, ','), '') from
                    mail_recipient r join mail_batch b on b.id=r.batch_id
                    where b.batch_no=%s""", (bn,))
        detail = q("""select string_agg(r.user_id || ':' || r.status || '/' ||
                                     coalesce(r.error_code,'-'), ',')
                     from mail_recipient r join mail_batch b on b.id=r.batch_id
                     where b.batch_no=%s""", (bn,))[0]
        print(f"  excludeRules.unsubscribed={flag}: 批次 {bn} build={bs} "
              f"明细 {rows[0]} 行 {detail or '(无)'}")
        if rows[0] > 0:
            print(f"      ↑ 违反需求：退订用户（id={uid}）在任意 excludeRules 下都不应进明细")

    with psycopg.connect(DSN) as c:
        c.execute("update demo_users set unsubscribed = false where id = %s", (uid,))
        c.commit()


def v2_concurrent():
    print("\n── V2 并发 20 提交批次号冲突（P2-1）" + "─" * 33)
    results = []
    lock = threading.Lock()

    def one(i):
        code, resp = http("POST", "/api/campaigns", campaign(name=f"QA-V2-{i}-{int(time.time())}"))
        with lock:
            results.append((code, resp.get("batchNo") if isinstance(resp, dict) else None,
                            resp.get("code") if isinstance(resp, dict) else None))

    threads = [threading.Thread(target=one, args=(i,)) for i in range(20)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    codes = {}
    for c, _, _ in results:
        codes[c] = codes.get(c, 0) + 1
    bns = [b for _, b, _ in results if b]
    uniq = len(set(bns))
    errs = {e for _, _, e in results if e}
    print(f"  HTTP 码分布: {codes}")
    print(f"  拿到批次号 {len(bns)} 个，唯一 {uniq} 个")
    print(f"  错误码: {errs or '(无)'}")


def v3_long_fields():
    print("\n── V3 超长字段（P2-2）" + "─" * 43)
    cases = [
        ("campaign subject 300 字（列 255）", "POST", "/api/campaigns",
         lambda: campaign(name="QA-V3", subject="长" * 300)),
        ("template subject 300 字（列 255）", "POST", "/api/templates",
         lambda: {"name": "QA-V3T", "type": "营销转化", "subject": "长" * 300,
                  "sender": "M <no-reply@example.com>", "enabled": True}),
        ("template name 200 字（列 128）", "POST", "/api/templates",
         lambda: {"name": "N" * 200, "type": "营销转化", "subject": "ok",
                  "sender": "M <no-reply@example.com>", "enabled": True}),
    ]
    for label, m, p, bodyf in cases:
        code, resp = http(m, p, bodyf())
        print(f"  {label}: HTTP {code}  {str(resp)[:110]}")


def v4_email_leak():
    print("\n── V4 详情接口明文邮箱（P3-1）" + "─" * 36)
    with psycopg.connect(DSN) as c:
        pick = c.execute("select id, email from demo_users order by id limit 2").fetchall()
    picked = [{"id": i, "email": e} for i, e in pick]
    print(f"  选入收件人: {picked}")
    code, resp = http("POST", "/api/campaigns",
                      campaign(name="QA-V4", pickedUsers=picked,
                               segments=[], excludeRules={"unsubscribed": True, "internal": True}))
    bn = resp.get("batchNo") if isinstance(resp, dict) else None
    if not bn:
        print(f"  提交失败 {code} {resp}")
        return
    wait_build(bn)
    code, detail = http("GET", f"/api/campaigns/{bn}")
    raw = json.dumps(detail, ensure_ascii=False)
    full = [e for _, e in pick if e and e in raw]
    print(f"  GET /api/campaigns/{bn} → HTTP {code}")
    print(f"  picked_users 原文: {str(detail.get('picked_users'))[:160]}")
    print(f"  响应中出现完整邮箱: {full or '(无)'}")


def v5_last_error():
    print("\n── V5 失败批次 last_error 可读性（P3-3）" + "─" * 28)
    rows = q("""select batch_no, build_status, coalesce(left(last_error, 200),'(空)')
                from mail_batch where build_status = 'failed'
                order by id desc limit 3""")
    print(f"  最近失败的批次样本: {rows}")


def main():
    print(f"目标 {BASE}   DSN {DSN}")
    if login() != "200":
        print("登录失败，实例未就绪或演示数据源未开")
        return 2
    print("  admin 登录 200")
    v1_unsubscribed_bypass()
    v2_concurrent()
    v3_long_fields()
    v4_email_leak()
    v5_last_error()
    print("\n复核脚本执行完成。")
    return 0


if __name__ == "__main__":
    sys.exit(main())