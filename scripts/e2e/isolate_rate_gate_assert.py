#!/usr/bin/env python3
"""分离 verify.sh 第 9 组断言失败的两个可能原因。

背景：同一 HEAD 上连跑两次 verify.sh 得到 164/1 与 165/0，差异只在第 9 组
「低速率批次 next_at 在向后推进」这一条。它可能在两种情况下为假：

  R（断言竞态）：预约式 pacing 的 next_at 是锯齿波，每个周期有 ~1s 的
     「到点但 Worker 还没回推」窗口，单点采样会随机落进去。
  S（批次排队）：上一批次未发完时 Worker 不切走（见 SendWorker.runOnce 的
     while 循环），新批次在 t=0..N 秒内一封都不发，next_at 却停在创建时刻，
     于是采样必然得到 next_at <= now()。

本脚本做两组实验把它们分开：

  实验 A（隔离）：每轮之间等上一批次完全终结，队列里同时只有 1 个批次。
     断言仍失败 → R 成立（纯采样时点问题）。
  实验 B（排队）：连提 3 个批次，逐秒记录每个批次的首次发送时刻，
     用于量化「后提交批次被饿多久」。

用法：python scripts/e2e/isolate_rate_gate_assert.py [BASE_URL] [DSN]
"""
import json
import subprocess
import sys
import time

import psycopg

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_qa"
COOKIE = "/tmp/isolate-gate-cookie.txt"

BATCH = {
    "name": "isolate-rate-gate", "type": "营销转化", "subject": "限速断言语义",
    "sender": "Milly Studio <no-reply@example.com>",
    "segments": ["high", "mid", "low", "recent", "midlogin", "long", "unpaid"],
    "excludeRules": {"unsubscribed": True, "internal": True, "recent7d": False},
    "scheduleType": "now", "rate": 600, "priority": "normal", "sliceSize": 2,
    "blocks": [
        {"type": "brand", "id": "b1", "on": True, "order": 1,
         "brandName": "Milly Studio", "title": "联调", "subtitle": "模拟发送"},
        {"type": "text", "id": "t1", "on": True, "order": 2,
         "content": "你好 ${nickname}，这是一封测试邮件。", "align": "left", "fontSize": 15},
        {"type": "footer", "id": "f1", "on": True, "order": 99,
         "copyright": "© 2026 Milly Studio", "unsubscribeText": "不想再收到，点此退订",
         "privacyUrl": "https://example.com/privacy"},
    ],
}


def login():
    r = subprocess.run(
        ["curl", "-s", "-c", COOKIE, "-o", "/dev/null", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/auth/login", "-H", "Content-Type: application/json",
         "-d", json.dumps({"username": "admin", "password": "Admin@12345"})],
        capture_output=True, text=True)
    return r.stdout.strip()


def submit():
    r = subprocess.run(
        ["curl", "-s", "-b", COOKIE, "-o", "/tmp/isolate-gate-resp.json", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/campaigns", "-H", "Content-Type: application/json",
         "-d", json.dumps(BATCH)], capture_output=True, text=True)
    try:
        return r.stdout.strip(), json.load(open("/tmp/isolate-gate-resp.json"))
    except Exception:
        return r.stdout.strip(), {}


def probe(batch_no):
    with psycopg.connect(DSN, autocommit=True) as c:
        return c.execute(
            """select count(*) filter (where g.next_at > now()),
                      extract(epoch from (g.next_at - now())) * 1000,
                      b.ok_cnt, b.total, b.status, b.build_status,
                      (select count(*) from mail_recipient r
                        where r.batch_id=b.id and r.status='pending')
               from mail_rate_gate g join mail_batch b on b.id = g.batch_id
               where b.batch_no = %s
               group by g.next_at, b.ok_cnt, b.total, b.status, b.build_status, b.id""",
            (batch_no,)).fetchone()


def queue_busy():
    """是否还有「真正能发」的批次在队列里。

    注意：只统计 status IN (sending,paused) **且 build_status='done'** 的批次。
    构建卡死在 building 的批次（P1-1）永远不会被 Worker 领取，若把它算作
    "忙"，隔离实验会被一个死批次永久阻塞——这是本轮真实踩到的坑。
    """
    with psycopg.connect(DSN, autocommit=True) as c:
        n = c.execute("select count(*) from mail_batch where status in ('sending','paused') "
                      "and build_status = 'done' "
                      "and created_at > now() - interval '30 minutes'").fetchone()[0]
        stuck = c.execute("select count(*) from mail_batch where status = 'sending' "
                          "and build_status = 'building' "
                          "and created_at < now() - interval '60 seconds'").fetchone()[0]
    if stuck:
        print(f"  [注意] 另有 {stuck} 个批次卡在 building（P1-1 构建竞态），不计入队列忙碌")
    return n


def wait_idle(timeout=120):
    t0 = time.time()
    while time.time() - t0 < timeout:
        if queue_busy() == 0:
            return True
        time.sleep(2)
    return False


def wait_finished(bn, timeout=90):
    t0 = time.time()
    while time.time() - t0 < timeout:
        st = probe(bn)
        if st and st[6] == 0 and st[4] in ("sent", "partial", "failed"):
            return True
        time.sleep(1)
    return False


def experiment_a(rounds=6):
    print("=" * 72)
    print("实验 A：隔离环境（同时仅 1 个批次）复刻 verify.sh 第 9 组断言")
    print("=" * 72)
    res = []
    for k in range(rounds):
        if not wait_idle():
            print("  队列未清空，跳过剩余轮次")
            break
        code, resp = submit()
        bn = resp.get("batchNo")
        if code != "200" or not bn:
            print(f"[A{k}] 提交 HTTP {code} {resp}")
            continue
        time.sleep(4)
        _ = probe(bn)
        time.sleep(6)
        st = probe(bn)
        if st is None:
            continue
        av, delta, ok, total, status, build, pending = st
        print(f"[A{k}] {bn}  断言值={av} → {'PASS' if av == 1 else 'FAIL'}   "
              f"Δnext_at={round(delta) if delta is not None else None}ms  "
              f"ok={ok}/{total} pending={pending} {status}/{build}")
        res.append(av)
        wait_finished(bn)
    p = sum(1 for v in res if v == 1)
    print(f"\n实验 A 结果：{p} 通过 / {len(res) - p} 失败 / {len(res)} 轮")
    print("解读：隔离环境下仍失败 → 断言依赖采样时点（R 成立）")
    return res


def experiment_b():
    print("\n" + "=" * 72)
    print("实验 B：连提 3 个 rate=600 批次（各 6 人），观测后提交批次的首发延迟")
    print("=" * 72)
    if not wait_idle():
        print("  队列未清空，跳过实验 B")
        return []
    subs = []
    for _ in range(3):
        code, resp = submit()
        bn = resp.get("batchNo")
        print(f"  提交 {bn}  HTTP {code}")
        subs.append((bn, time.time()))
        time.sleep(0.5)
    t_base = subs[0][1]

    first_ok = {}
    t_end = time.time() + 200
    while time.time() < t_end:
        all_done = True
        for bn, _ in subs:
            st = probe(bn)
            if st is None:
                continue
            ok, pending, status = st[2], st[6], st[4]
            if ok > 0 and bn not in first_ok:
                first_ok[bn] = True
            if status not in ("sent", "partial", "failed"):
                all_done = False
        if all_done:
            break
        time.sleep(1)

    print("\n  各批次时间线：")
    rows = []
    for i, (bn, t_sub) in enumerate(subs):
        st = probe(bn)
        if st is None:
            continue
        av, delta, ok, total, status, build, pending = st
        # 首次发送时刻：用明细的 sent 时间反推
        with psycopg.connect(DSN, autocommit=True) as c:
            firstsent = c.execute(
                """select min(r.sent_at) from mail_recipient r
                    join mail_batch b on b.id=r.batch_id where b.batch_no=%s""",
                (bn,)).fetchone()[0]
        delay = (firstsent - t_sub).total_seconds() if firstsent else None
        t_rel = (firstsent - t_base).total_seconds() if firstsent else None
        print(f"  #{i} {bn}  提交于 +{t_sub - t_base:.1f}s  "
              f"首封发出 +{t_rel:.1f}s"
              f"（自身延迟 {delay:.1f}s）  终态 {status}/{build} ok={ok}/{total}")
        rows.append((bn, delay, status, ok, total))
    print("\n  说明：rate=600 时单批次 6 人需 6×6=36s；若批次串行，第 2/3 个批次")
    print("        的首封延迟应分别≈36s、≈72s；若并发轮转，三者应都在数秒内。")
    return rows


def main():
    if login() != "200":
        print("登录失败")
        return 2
    a = experiment_a()
    b = experiment_b()

    print("\n" + "=" * 72)
    print("汇总结论")
    print("=" * 72)
    if a:
        p = sum(1 for v in a if v == 1)
        print(f"实验 A：隔离条件下断言 {p}/{len(a)} 通过 → "
              f"{'存在采样竞态' if p != len(a) else '隔离条件下稳定通过'}")
    if b:
        d = [r[1] for r in b if r[1] is not None]
        if len(d) >= 2:
            print(f"实验 B：批次首封延迟 {[round(x,1) for x in d]} 秒")
            serial = d[-1] > 20
            print(f"        判定：{'批次串行推进（后提交批次被饿）' if serial else '批次并发轮转正常'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())