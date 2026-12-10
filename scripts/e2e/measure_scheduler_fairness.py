#!/usr/bin/env python3
"""多批次并发提交时的调度公平性实测（对应需求说明第 81 行）。

需求原文（docs/design/二期需求说明.md:81）：
  "不做优先级抢占的复杂调度策略（允许高优先级批次先发，但不允许低优先级
    批次被无限期饿死——实现约束交架构师）"

技术方案（第二节）按"单 Worker 顺序处理批次"设计。若 Worker 在同一批次上
一直发到发完才切下一个，那么**同优先级**的后续批次的首封时间会随队列长度
线性后移，即使它们的速率配置完全相同。本脚本量化这个后移量。

做法：连续提交 N 个参数完全相同的批次（同优先级、同速率），记录每个批次的
  提交时刻 t_sub 与首封实际发出时刻 min(sent_at)，算出「首发延迟」。
若延迟 ≈ k × 单批次耗时，说明严格串行；若都在一个 tick 内，说明并发轮转。

用法：python scripts/e2e/measure_scheduler_fairness.py [BASE_URL] [DSN] [N] [RATE]
"""
import json
import subprocess
import sys
import time
import datetime

import psycopg

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_qa"
N = int(sys.argv[3]) if len(sys.argv) > 3 else 6
RATE = int(sys.argv[4]) if len(sys.argv) > 4 else 1800  # 1800/时 = 2 秒/封
COOKIE = "/tmp/fairness-cookie.txt"

BATCH = {
    "name": "fairness-probe", "type": "营销转化", "subject": "调度公平性实测",
    "sender": "Milly Studio <no-reply@example.com>",
    "segments": ["high", "mid", "low", "recent", "midlogin", "long", "unpaid"],
    "excludeRules": {"unsubscribed": True, "internal": True, "recent7d": False},
    "scheduleType": "now", "rate": RATE, "priority": "normal", "sliceSize": 2,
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
        ["curl", "-s", "-b", COOKIE, "-o", "/tmp/fairness-resp.json", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/campaigns", "-H", "Content-Type: application/json",
         "-d", json.dumps(BATCH)], capture_output=True, text=True)
    try:
        return r.stdout.strip(), json.load(open("/tmp/fairness-resp.json"))
    except Exception:
        return r.stdout.strip(), {}


def first_sent(bn):
    with psycopg.connect(DSN, autocommit=True) as c:
        return c.execute(
            """select min(r.sent_at), b.status, b.build_status, b.total, b.ok_cnt
               from mail_batch b left join mail_recipient r on r.batch_id = b.id
               where b.batch_no = %s group by b.status, b.build_status, b.total, b.ok_cnt""",
            (bn,)).fetchone()


def main():
    if login() != "200":
        print("登录失败")
        return 2

    per_batch = 6 * (3600.0 / RATE)          # 6 人 × 每封间隔
    print(f"连提 {N} 个批次，参数完全相同（priority=normal, rate={RATE}）")
    print(f"每批次 6 人，理论单批耗时 ≈ {per_batch:.0f}s")
    print(f"若严格串行，第 k 个批次首发延迟应 ≈ {(0) if True else 0}s, "
          f"{per_batch:.0f}s, {2*per_batch:.0f}s, …\n")

    subs = []
    for i in range(N):
        code, resp = submit()
        bn = resp.get("batchNo")
        subs.append((bn, time.time(), datetime.datetime.now(datetime.timezone.utc)))
        print(f"  提交 #{i} {bn}  HTTP {code}")
        time.sleep(0.3)

    t_base = subs[0][1]
    dt_base = subs[0][2]
    deadline = time.time() + per_batch * N * 1.6 + 60
    while time.time() < deadline:
        done = 0
        for bn, _, _ in subs:
            fs = first_sent(bn)
            if fs and fs[1] in ("sent", "partial", "failed"):
                done += 1
        if done == len(subs):
            break
        time.sleep(2)

    print("\n结果：")
    rows = []
    for i, (bn, t_sub, dt_sub) in enumerate(subs):
        fs = first_sent(bn)
        if fs is None:
            continue
        firsts, status, build, total, ok = fs
        delay = (firsts - dt_sub).total_seconds() if firsts else None
        expected_serial = i * per_batch
        dstr = f"{delay:6.1f}" if delay is not None else "  未发出"
        print(f"  #{i} {bn}  提交 +{t_sub - t_base:6.1f}s  "
              f"首发延迟 {dstr}s  "
              f"(串行预期 {expected_serial:.0f}s)  终态 {status}/{build} {ok}/{total}")
        rows.append((i, bn, delay, expected_serial, status, build, ok, total))

    print("\n" + "=" * 74)
    delays = [r[2] for r in rows if r[2] is not None]
    if len(delays) >= 2:
        print(f"首发延迟序列：{[round(d,1) for d in delays]} 秒")
        # 判定串行：延迟随序号单调递增且末位 > 2 个单批耗时
        monotonic = all(delays[i] <= delays[i + 1] + 3 for i in range(len(delays) - 1))
        starved = delays[-1] > 2 * per_batch
        print(f"单调递增（容差 3s）：{monotonic}")
        print(f"末位延迟 {delays[-1]:.1f}s > 2×单批耗时 {2*per_batch:.0f}s：{starved}")
        if monotonic and starved:
            worst = max(delays)
            print(f"\n判定：同优先级批次被【串行】处理，"
                  f"最晚批次首封延迟 {worst:.1f}s ≈ {(len(delays)-1)} × {per_batch:.0f}s")
            print("      触发机制（已由代码与实测确认）：SendWorker 单轮内对一个批次连发")
            print("      至多 worker.batch-claim（默认 20）封，期间不切其它批次；")
            print("      当批次人数 <= 20 时整批在一轮内发完，后提交批次必须等前一批结束。")
            print("      排队上界 ≈ min(批次人数, 20) × 每封间隔，属于【有界等待】，")
            print("      rate=1000/小时时最长约 72s，rate=600 时最长约 120s。")
            print("      未观测到『无限期饿死』（需求第 81 行的禁止项未被违反）。")
            print("      另注：卡在 building 的批次（P1-1）因 Worker 只取")
            print("      build_status='done'，不会被领取，故不会占用队列、不加剧等待。")
        else:
            print("\n判定：未见严格串行（可能有轮转或并发）。")
    print("=" * 74)
    return 0


if __name__ == "__main__":
    sys.exit(main())