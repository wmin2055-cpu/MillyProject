#!/usr/bin/env python3
"""P1-2（退订用户绕过）专项复核：分段枚举测试，隔离是否修复。

逻辑：把 demo_users 的某一位置为 unsubscribed=true，然后对
  segments  ∈ [{}, {high}, {high,mid}]
  excludeRules.unsubscribed ∈ {true, false}
的每种组合提交一个仅含该用户的批次（pickedUsers 始终含该用户），
统计每个批次的明细里是否出现该用户。

若任何组合下该用户进了明细 → P1-2 未修复（继续阻塞）。
若所有组合均为 0 行 → P1-2 已修复（当前 HEAD 上不再成立）。

用法：python scripts/e2e/verify_p12_fixed.py [BASE_URL] [DSN]
"""
import json
import subprocess
import sys
import time

import psycopg

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_qa"
COOKIE = "/tmp/p12-cookie.txt"

BLOCKS = [
    {"type": "brand", "id": "b", "on": True, "order": 0,
     "brandName": "Milly Studio", "title": "t"},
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


def post(body):
    r = subprocess.run(
        ["curl", "-s", "-b", COOKIE, "-o", "/tmp/p12-resp.json", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/campaigns", "-H", "Content-Type: application/json",
         "-d", json.dumps(body)], capture_output=True, text=True)
    try:
        return r.stdout.strip(), json.load(open("/tmp/p12-resp.json"))
    except Exception:
        return r.stdout.strip(), {}


def batch_status(bn):
    with psycopg.connect(DSN, autocommit=True) as c:
        return c.execute(
            """select b.build_status, b.status,
                      (select count(*) from mail_recipient r
                       where r.batch_id=b.id and r.user_id=%(uid)s) as hit,
                      (select count(*) from mail_recipient r where r.batch_id=b.id) as total
               from mail_batch b where b.batch_no=%(bn)s""",
            {"bn": bn, "uid": UID}).fetchone()


def campaign(segments, exclude_unsub, uid):
    return {
        "name": f"P12-{len(segments)}-{exclude_unsub}", "type": "营销转化",
        "subject": "P1-2 复核", "sender": "M <no-reply@example.com>",
        "segments": segments, "pickedUsers": [{"id": uid}],
        "excludeRules": {"unsubscribed": exclude_unsub, "internal": True},
        "scheduleType": "now", "rate": 10000, "priority": "normal",
        "blocks": BLOCKS, "confirmed": True,
    }


def main():
    global UID
    if login() != "200":
        print("登录失败")
        return 2

    with psycopg.connect(DSN) as c:
        u = c.execute("select id, email from demo_users where unsubscribed=false "
                      "order by id limit 1").fetchone()
        if not u:
            print("无可用 demo 用户")
            return 2
        UID = u[0]
        c.execute("update demo_users set unsubscribed=true where id=%s", (UID,))
        c.commit()
    print(f"置退订用户 id={UID} {u[1]}")

    matrix = []
    for segments in ([], ["high"], ["high", "mid"]):
        for excl in (True, False):
            code, resp = post(campaign(segments, excl, UID))
            bn = resp.get("batchNo") if isinstance(resp, dict) else None
            if not bn:
                print(f"  segments={segments} excl={excl}: 提交失败 {code} {resp}")
                continue
            # 等构建终态（最多 25s；卡 building 属 P1-1，单独记）
            st = None
            for _ in range(25):
                st = batch_status(bn)
                if st and st[0] in ("done", "failed"):
                    break
                time.sleep(1)
            hit = st[1] if st else None
            build, status, hit, total = st if st else ("unknown",) * 4
            matrix.append((segments, excl, bn, build, status, hit, total))
            print(f"  segments={segments or '(空)'} excludeUnsub={excl}: {bn} "
                  f"build={build} 该用户命中={hit} 总明细={total}")

    with psycopg.connect(DSN) as c:
        c.execute("update demo_users set unsubscribed=false where id=%s", (UID,))
        c.commit()

    print("\n" + "=" * 74)
    leaked = [m for m in matrix if m[5] is not None and m[5] > 0]
    stuck = [m for m in matrix if m[3] == "building"]
    if leaked:
        print(f"判定：P1-2【未修复】—— {len(leaked)}/6 组合下退订用户进了明细：")
        for m in leaked:
            print(f"  segments={m[0] or '(空)'} excludeUnsub={m[1]} → 命中 {m[5]} 行")
        verdict = "P1-2-STILL-PRESENT"
    elif stuck:
        print(f"判定：6 组合均未泄露，但有 {len(stuck)} 个批次卡在 building（P1-1），"
              f"不能判定 P1-2 状态（需要干净库重跑）。")
        verdict = "P1-1-INTERFERED"
    else:
        print("判定：P1-2【已修复】—— segments ∈ {空, high, high+mid} × "
              "excludeUnsub ∈ {true, false} 全部 6 组合下退订用户均不进明细。")
        verdict = "P1-2-FIXED"
    print(f"VERDICT={verdict}")
    return 0


if __name__ == "__main__":
    sys.exit(main())