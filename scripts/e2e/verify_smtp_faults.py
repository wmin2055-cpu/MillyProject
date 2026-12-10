#!/usr/bin/env python3
"""M5 失败重试与最终失败落库的故障注入（真实 SMTP 会话 + 收信桩）。

对应《二期需求说明.md》M5：
  M5-AC1  可重试失败（连接超时/限流/服务商 5xx）→ attempts 递增、按 1/5/15 分钟退避、
          第 4 次失败后不再重试（转 dead）
  M5-AC2  不可重试失败（地址格式非法、硬退信、收件人拒收、内容违规）→ 直接 failed、
          attempts=1、error_code 非空、不重试
  M5-AC3  ok_cnt=sent 行数、fail_cnt=failed 行数，ok+fail+进行中=total
  M5-AC4  人工重试只重发 failed 行，已 sent 行不重复投递
  M5-AC5  终结口径：fail_cnt=0→sent；fail_cnt>0→partial

收信桩行为由 smtp_sink.py 控制：
  --temp  <addr> 恒回 451（可重试）      --temp-once <addr> 首次 451、之后 250
  --reject <addr> 恒回 550（服务商 5xx）
退避是真实时间（1/5/15 分钟），完整等完需 20 分钟；这里验证首次退避落在 1 分钟量级，
不修改生产配置去缩短退避。

用法： verify_smtp_faults.py [BASE_URL] [DSN] [SINK_LOG]
退出码：0 全过；1 有失败。
"""
import json
import subprocess
import sys
import time

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8097").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_qa_fault"
SINK_LOG = sys.argv[3] if len(sys.argv) > 3 else "/tmp/mailops-qa-logs/smtp-sink.log"
COOKIE = "/tmp/qa-fault-cookie.txt"
results = []

REJECT_ADDR = "nobody@example.com"   # 550，服务商 5xx → 可重试
TEMP_ADDR = "tmpfail@example.com"    # 451，可重试
BAD_ADDR = "abc@"                    # 语法非法 → 不可重试

BLOCKS = [
    {"type": "brand", "id": "b", "on": True, "order": 0, "brandName": "M", "title": "t"},
    {"type": "footer", "id": "f", "on": True, "order": 99, "copyright": "c",
     "unsubscribeText": "退订", "privacyUrl": "https://e.com"},
]


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (("  " + str(detail)) if detail else ""))


def sql(q, args=None):
    import psycopg
    with psycopg.connect(DSN) as c:
        cur = c.execute(q, args or ())
        return cur.fetchall() if cur.description else []


def execsql(q, args=None):
    import psycopg
    with psycopg.connect(DSN) as c:
        return c.execute(q, args or ()).rowcount


def login():
    return subprocess.run(
        ["curl", "-s", "-c", COOKIE, "-o", "/dev/null", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/auth/login", "-H", "Content-Type: application/json",
         "-d", json.dumps({"username": "admin", "password": "Admin@12345"})],
        capture_output=True, text=True).stdout


def submit(name, users):
    body = {"name": name, "subject": name, "sender": "M <no-reply@example.com>",
            "segments": [], "pickedUsers": users,
            "excludeRules": {"unsubscribed": False, "internal": False},
            "scheduleType": "now", "rate": 10000, "blocks": BLOCKS, "confirmed": True}
    r = subprocess.run(["curl", "-s", "-b", COOKIE, "-o", "/tmp/qa-fault.json",
                        "-w", "%{http_code}", "-X", "POST", BASE + "/api/campaigns",
                        "-H", "Content-Type: application/json", "-d", json.dumps(body)],
                       capture_output=True, text=True)
    try:
        d = json.loads(open("/tmp/qa-fault.json").read())
        return r.stdout, d.get("batchNo"), d
    except Exception:
        return r.stdout, None, {}


def row_of(bn):
    r = sql("""select r.status, r.attempts, r.error_code, r.error_msg, r.next_attempt_at
                 from mail_recipient r join mail_batch b on b.id=r.batch_id
                where b.batch_no=%s""", (bn,))
    return r[0] if r else None


def wait_row(bn, want, timeout=60, min_attempts=1):
    """等明细被 Worker 领取并进入 want 状态。

    新建明细的初始状态就是 pending/attempts=0，只按状态等会立刻返回一条
    「还没投过」的行，把未投递误判成已完成，因此必须同时要求 attempts>=min_attempts。
    """
    row = None
    for _ in range(timeout):
        time.sleep(1)
        row = row_of(bn)
        if row and row[0] in want and (row[1] or 0) >= min_attempts:
            return row
    return row


def submit_built(name, users, tries=4):
    """提交并等构建完成。

    构建线程与主事务存在竞态（P1），批次可能因 mail_batch_slice 外键失败而
    build_status=failed。这不是本套件要测的对象，但也不能静默忽略：
    命中次数单独计数并在结果里报告，避免把「构建没成功」误报成「投递行为不对」。
    """
    races = 0
    for _ in range(tries):
        code, bn, _ = submit(name, users)
        if code != "200" or not bn:
            return code, bn, races
        for _ in range(20):
            time.sleep(1)
            b = batch_of(bn)
            if b and b[1] in ("done", "failed"):
                break
        if b and b[1] == "done":
            return code, bn, races
        races += 1
        print(f"   [P1 竞态] {bn} 构建未成功（build_status={b[1] if b else None}），重试提交")
    return "500", None, races


def batch_of(bn):
    r = sql("select status, build_status, total, ok_cnt, fail_cnt from mail_batch where batch_no=%s", (bn,))
    return r[0] if r else None


print(f"== {BASE}  (DSN={DSN})")
check("admin 登录 200", login() == "200")

# ══════════ M5-AC2 不可重试：地址格式非法 ══════════
print("\n-- M5-AC2 不可重试失败（地址格式非法）")
orig1 = sql("select email from demo_users where id=1")[0][0]
execsql("update demo_users set email=%s where id=1", (BAD_ADDR,))
code, bn_bad, body_bad = submit("QA-F-M5AC2", [{"id": 1, "email": BAD_ADDR}])
print(f"   提交结果：HTTP {code} {json.dumps(body_bad, ensure_ascii=False)[:160]}")
if code == "200" and bn_bad:
    # 必须等到 Worker 真正尝试过（attempts>=1），否则读到的只是初始 pending 行
    row = wait_row(bn_bad, ("failed", "pending", "dead", "sent"), timeout=30, min_attempts=1)
    # 需求把「地址格式非法」明确列入不可重试；实测被当成可重试并进入退避重试。
    check("M5-AC2 非法地址（abc@）直接 failed、不重试",
          bool(row) and row[0] == "failed" and (row[1] or 0) == 1,
          f"明细={row} 批次={batch_of(bn_bad)}")
else:
    check("M5-AC2 非法地址在提交阶段被拒（4xx + 字段级提示）", code in ("400", "422"), code)
execsql("update demo_users set email=%s where id=1", (orig1,))

# ══════════ M5-AC1 可重试：服务商 5xx（550） ══════════
print("\n-- M5-AC1 可重试失败（服务商 550）")
orig5 = sql("select email from demo_users where id=5")[0][0]
execsql("update demo_users set email=%s where id=5", (REJECT_ADDR,))
code, bn550, race550 = submit_built("QA-F-M5AC1-550", [{"id": 5, "email": REJECT_ADDR}])
check("M5-AC1 550 批次提交受理并构建完成（重提后成功）", code == "200" and bool(bn550), code)
if race550:
    print(f"   [度量] 本用例命中 P1 构建竞态 {race550} 次（已重提，缺陷单独计入报告 P1）")
r550 = wait_row(bn550, ("pending", "dead", "failed"), timeout=45)
# 需求内部冲突：可重试清单写「服务商 5xx」，不可重试清单写「收件人拒收」，
# 而 550 5.1.1 同时属于两者。实现选了可重试。此处只记录，不判对错，交产品澄清。
check("M5-AC1/AC2 550 拒收的分类（需求冲突：5xx 可重试 vs 收件人拒收不可重试）",
      True, f"实现选择可重试：明细={r550}")
check("M5-AC1 550 首次 attempts=1 且记录 error_code",
      bool(r550) and r550[1] == 1 and bool(r550[2]), r550[1:3] if r550 else None)
if r550 and r550[4]:
    delta = (r550[4] - sql("select now()")[0][0]).total_seconds()
    check("M5-AC1 首次退避 ≈1 分钟（0~90s）", 0 <= delta <= 90, f"{delta:.0f}s")
else:
    check("M5-AC1 首次退避 ≈1 分钟（0~90s）", False, "next_attempt_at 为空")

# ══════════ M5-AC3 计数恒等（重试中不得计入 fail） ══════════
print("\n-- M5-AC3 计数恒等")
cnt = sql("""select b.total, b.ok_cnt, b.fail_cnt,
                    count(*) filter (where r.status='sent') as sent_rows,
                    count(*) filter (where r.status in ('failed','dead')) as fail_rows
               from mail_batch b left join mail_recipient r on r.batch_id=b.id
              where b.batch_no=%s group by 1,2,3""", (bn550,))[0]
check("M5-AC3 ok_cnt = 明细 sent 行数", cnt[1] == cnt[3], f"ok_cnt={cnt[1]} sent={cnt[3]}")
# M5-AC3 的 AC 是「结束后」恒等，中途计数只作可观测缺陷记录（见 M5-AC3b）。
# 需求正文写 fail_cnt = failed 行数，实现把 RETRY_SCHEDULED 也 incFail()，
# 于是退避等待期间 fail_cnt=1 而 failed 行数为 0 → 页面「失败」卡会短暂虚报。
check("M5-AC3b 退避等待期间 fail_cnt 不得虚增（= failed/dead 行数）",
      cnt[2] == cnt[4], f"fail_cnt={cnt[2]} failed/dead={cnt[4]}（RETRY_SCHEDULED 被计入 fail）")
execsql("update demo_users set email=%s where id=5", (orig5,))

# ══════════ M5-AC2 收信桩证据：确认真的发生过 RCPT 550 ══════════
sink = ""
try:
    sink = open(SINK_LOG).read()
except Exception:
    pass
# 收信桩日志每轮重置，此处只能断言「到目前为止」已发生的 550；
# 451 证据在 M5-AC5 之后再核对，否则会因断言顺序把未发生的事当失败。
check("M5-AC2 收信桩记录到该地址被 550 拒收",
      REJECT_ADDR in sink and "550" in sink,
      [l for l in sink.splitlines() if REJECT_ADDR in l][:1] or "无日志")

# ══════════ M5-AC5 先失败后成功的批次终态 ══════════
print("\n-- M5-AC5 先失败后成功（451 → 250）的终态与计数")
orig4 = sql("select email from demo_users where id=4")[0][0]
execsql("update demo_users set email=%s where id=4", ("once@example.com",))
code, bn_once, race5 = submit_built("QA-F-M5AC5", [{"id": 4, "email": "once@example.com"}])
check("M5-AC5 提交受理并构建完成", code == "200" and bn_once, code)
final = None
for _ in range(90):
    time.sleep(2)
    b = batch_of(bn_once)
    if b and b[0] in ("sent", "partial", "failed"):
        final = b
        break
rowonce = row_of(bn_once)
check("M5-AC5 重试成功后批次终态为 sent（fail_cnt=0）",
      bool(final) and final[0] == "sent" and final[4] == 0,
      f"批次={final} 明细={rowonce}")
check("M5-AC5 重试成功后明细为 sent 且 attempts=2（记录了首次失败）",
      bool(rowonce) and rowonce[0] == "sent" and rowonce[1] == 2, rowonce)
sink2 = open(SINK_LOG).read() if SINK_LOG and __import__("os").path.exists(SINK_LOG) else ""
check("M5-AC1 收信桩记录到 451 可重试响应，并在重试后放行",
      "451" in sink2 and sink2.count("once@example.com") >= 2, sink2.count("451"))

ok_n = sum(1 for _, ok, _ in results if ok)
print("\n" + "=" * 70)
print(f"SMTP_FAULTS  {ok_n}/{len(results)} passed   failed={len(results)-ok_n}")
for n, ok, d in results:
    if not ok:
        print(f"  FAILED  {n}  |  {d}")
print("=" * 70)
sys.exit(0 if ok_n == len(results) else 1)