#!/usr/bin/env python3
"""P1-1 收件人构建竞态专项复现（对应 docs/qa/二期测试报告.md 的 P1-1）。

做法：连续提交 N 个「立即发送」批次，对每个批次轮询 build_status，
统计有多少个永久停在 building（等满 timeout 仍未进终态）。

用法：
  /opt/data/.venv/bin/python scripts/e2e/repro_build_race.py [BASE_URL] [N] [TIMEOUT]

默认 BASE_URL=http://127.0.0.1:8099，N=12，TIMEOUT=45。
退出码 1 表示复现到卡死批次（即缺陷存在）。
"""
import json
import subprocess
import sys
import time

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099"
N = int(sys.argv[2]) if len(sys.argv) > 2 else 12
TIMEOUT = int(sys.argv[3]) if len(sys.argv) > 3 else 45
COOKIE = "/tmp/repro-race-cookie.txt"

BLOCKS = [
    {"type": "brand", "id": "b", "on": True, "order": 0, "brandName": "Milly Studio", "title": "t"},
    {"type": "footer", "id": "f", "on": True, "order": 99, "copyright": "c",
     "unsubscribeText": "退订", "privacyUrl": "https://example.com/privacy"},
]


def login():
    r = subprocess.run(
        ["curl", "-s", "-c", COOKIE, "-o", "/dev/null", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/auth/login", "-H", "Content-Type: application/json",
         "-d", json.dumps({"username": "admin", "password": "Admin@12345"})],
        capture_output=True, text=True)
    return r.stdout.strip()


def post_campaign(name):
    body = {
        "name": name, "subject": "P1竞态复现", "sender": "M <no-reply@example.com>",
        "segments": ["high"], "excludeRules": {"unsubscribed": True, "internal": True},
        "scheduleType": "now", "rate": 10000, "blocks": BLOCKS, "confirmed": True,
    }
    r = subprocess.run(
        ["curl", "-s", "-b", COOKIE, "-o", "/tmp/repro-race-resp.json", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/campaigns", "-H", "Content-Type: application/json",
         "-d", json.dumps(body)], capture_output=True, text=True)
    try:
        return r.stdout.strip(), json.load(open("/tmp/repro-race-resp.json"))
    except Exception:
        return r.stdout.strip(), {}


def progress(bn):
    r = subprocess.run(["curl", "-s", "-b", COOKIE, "-o", "/tmp/repro-race-prog.json",
                        "-w", "%{http_code}", BASE + f"/api/campaigns/{bn}/progress"],
                       capture_output=True, text=True)
    try:
        return json.load(open("/tmp/repro-race-prog.json"))
    except Exception:
        return {}


def detail(bn):
    r = subprocess.run(["curl", "-s", "-b", COOKIE, "-o", "/tmp/repro-race-detail.json",
                        "-w", "%{http_code}", BASE + f"/api/campaigns/{bn}"],
                       capture_output=True, text=True)
    try:
        return json.load(open("/tmp/repro-race-detail.json"))
    except Exception:
        return {}


def main():
    code = login()
    if code != "200":
        print(f"登录失败 HTTP {code}，确认实例已启动且演示数据源已允许")
        return 2

    print(f"目标 {BASE}，连续提交 {N} 次立即发送批次，卡死判定超时 {TIMEOUT}s\n")
    done, failed, stuck, rejected = [], [], [], []

    for k in range(N):
        code, resp = post_campaign(f"QA-RACE-{k}-{int(time.time())}")
        bn = resp.get("batchNo") if isinstance(resp, dict) else None
        if code != "200" or not bn:
            rejected.append((k, code, resp.get("code") if isinstance(resp, dict) else None))
            print(f"  #{k:<2} 提交被拒 HTTP {code}  {resp.get('code') if isinstance(resp, dict) else ''}")
            continue

        last, last_err = None, ""
        for _ in range(TIMEOUT):
            d = detail(bn)
            last = d.get("build_status")
            last_err = (d.get("last_error") or "").strip()
            if last in ("done", "failed"):
                break
            time.sleep(1)

        if last == "done":
            done.append(bn)
            print(f"  #{k:<2} {bn}  build_status=done")
        elif last == "failed":
            failed.append(bn)
            print(f"  #{k:<2} {bn}  build_status=failed  {last_err[:70]}")
        else:
            stuck.append(bn)
            print(f"  #{k:<2} {bn}  build_status={last}  ← 永久卡死（{TIMEOUT}s 无变化）")

    print("\n" + "=" * 68)
    print(f"done={len(done)}  failed={len(failed)}  stuck={len(stuck)}  提交被拒={len(rejected)}")
    if stuck:
        print(f"卡死率 = {len(stuck)}/{N} = {len(stuck) / N * 100:.0f}%")
        print("卡死批次号：")
        for bn in stuck:
            print(f"  {bn}   → 打开 {BASE}/#/detail/{bn} 可看到「收件人构建中（已完成 0 条）」且不会自愈")
    print("=" * 68)
    return 1 if stuck else 0


if __name__ == "__main__":
    sys.exit(main())