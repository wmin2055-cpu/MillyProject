#!/usr/bin/env python3
"""MailOps 二期后端验收断言（mock 通道），对应《二期需求说明.md》第 2 节验收条目。

每条断言都是黑盒 API 调用 + 直连数据库交叉核对；断言失败表示需求未达标，不是脚本问题。
需要 MAIL_ALLOW_DEMO_SOURCE=true 的实例（收件人来源为演示表）。

用法：
  /opt/data/.venv/bin/python scripts/e2e/verify_backend_suite.py [BASE_URL] [DSN]
默认 BASE_URL=http://127.0.0.1:8099，DSN=postgresql://mailops@127.0.0.1:5432/mailops_qa
退出码：0 全过；1 有失败。
"""
import base64
import hashlib
import hmac as hmaclib
import json
import os
import subprocess
import sys
import threading
import time

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8099").rstrip("/")
DSN = sys.argv[2] if len(sys.argv) > 2 else "postgresql://mailops@127.0.0.1:5432/mailops_qa"
COOKIE = os.environ.get("QA_COOKIE") or f"/tmp/qa-be-cookie-{os.getpid()}.txt"
# 退订密钥必须与受测实例一致（B-2 之后仓库里不再有可用的默认值）。
# run_all.sh 会注入 MAIL_UNSUBSCRIBE_SECRET；这里只读环境，不写死任何密钥。
UNSUB_SECRET = os.environ.get("MAIL_UNSUBSCRIBE_SECRET", "")
results = []

BLOCKS_OK = [
    {"type": "brand", "id": "b", "on": True, "order": 0, "brandName": "M", "title": "t"},
    {"type": "footer", "id": "f", "on": True, "order": 99, "copyright": "c",
     "unsubscribeText": "退订", "privacyUrl": "https://e.com"},
]


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (("  " + str(detail)) if detail else ""))


def api(method, path, body=None, cookie=COOKIE):
    cmd = ["curl", "-s", "-b", cookie, "-o", "/tmp/qa-be-resp.json",
           "-w", "%{http_code}", "-X", method, BASE + path]
    if body is not None:
        cmd += ["-H", "Content-Type: application/json", "-d", json.dumps(body)]
    code = subprocess.run(cmd, capture_output=True, text=True).stdout
    raw = open("/tmp/qa-be-resp.json").read()
    try:
        return code, json.loads(raw)
    except Exception:
        return code, raw


def login(user="admin", pw="Admin@12345"):
    return subprocess.run(
        ["curl", "-s", "-c", COOKIE, "-o", "/dev/null", "-w", "%{http_code}",
         "-X", "POST", BASE + "/api/auth/login", "-H", "Content-Type: application/json",
         "-d", json.dumps({"username": user, "password": pw})],
        capture_output=True, text=True).stdout


def sql(q, args=None):
    import psycopg
    with psycopg.connect(DSN) as c:
        cur = c.execute(q, args or ())
        return cur.fetchall() if cur.description else []


def execsql(q, args=None):
    import psycopg
    with psycopg.connect(DSN) as c:
        return c.execute(q, args or ()).rowcount


def campaign(name, **over):
    body = {"name": name, "subject": name, "sender": "M <no-reply@example.com>",
            "segments": ["high"], "excludeRules": {"unsubscribed": True, "internal": True},
            "scheduleType": "now", "rate": 10000, "blocks": BLOCKS_OK, "confirmed": True}
    body.update(over)
    return body


def wait_terminal(batch_no, timeout=40):
    p = None
    for _ in range(timeout):
        _, p = api("GET", f"/api/campaigns/{batch_no}/progress")
        if isinstance(p, dict) and p.get("status") in ("sent", "partial", "failed"):
            return p
        time.sleep(1)
    return p


# P1 构建竞态计数器：构建线程与主事务竞态导致 mail_batch_slice 外键失败、
# 或回写 UPDATE 命中 0 行而永久停在 building。命中即记录，不静默重试。
P1_HITS = []


def wait_built(batch_no, timeout=25, expect_fail=False):
    """等构建阶段结束，返回 build_status。

    expect_fail=True 用于「本来就该构建失败」的用例（如未知分类）：
    此时 build_status=failed 是预期结果，不能记为 P1 竞态命中——否则会把
    正常路径误报成竞态，让 P1 的命中数虚高（本套自己踩过的坑）。
    """
    bs = None
    for _ in range(timeout):
        r = sql("select build_status, coalesce(left(last_error,120),'') "
                "from mail_batch where batch_no=%s", (batch_no,))
        if r:
            bs = r[0][0]
            if bs in ("done", "failed"):
                if bs == "failed" and not expect_fail:
                    P1_HITS.append((batch_no, r[0][1][:80]))
                return bs
        time.sleep(1)
    if bs == "building":
        P1_HITS.append((batch_no, "永久停留在 building（回写未生效）"))
    return bs


def submit_until_built(name, tries=4, **over):
    """提交并等构建完成；构建失败时重提，把竞态命中记到 P1_HITS 而不是掩盖。"""
    bn = None
    for _ in range(tries):
        _, resp = api("POST", "/api/campaigns", campaign(name, **over))
        bn = resp.get("batchNo") if isinstance(resp, dict) else None
        if not bn:
            return None, None
        if wait_built(bn) == "done":
            return bn, resp
    return bn, resp


def wait_rows(batch_no, timeout=40):
    """等明细行落到终态。批次 status 先变 sending，明细随后才发完，
    只看批次状态会把 pending 行误判成「已投递」。"""
    rows = []
    for _ in range(timeout):
        rows = rows_of(batch_no)
        if rows and all(r[2] in ("sent", "failed", "dead") for r in rows):
            return rows
        time.sleep(1)
    return rows


def rows_of(batch_no):
    return sql("""select r.user_id, r.email, r.status, r.attempts, r.error_code
                  from mail_recipient r join mail_batch b on b.id = r.batch_id
                  where b.batch_no = %s order by r.id""", (batch_no,))


print(f"== {BASE}  (DSN={DSN})")
check("admin 登录 200", login() == "200")

# ══════════ M1-AC5 操作人取自登录身份，忽略请求体伪造 ══════════
code, resp = api("POST", "/api/campaigns",
                 campaign("QA-M1AC5", createdBy="other", operator="hacker"))
bn = resp.get("batchNo") if isinstance(resp, dict) else None
wait_built(bn)
check("M1-AC5 请求体伪造 createdBy 仍受理", code == "200" and bn, code)
check("M1-AC5 落库 created_by=admin（非伪造值）",
      bn and sql("select created_by from mail_batch where batch_no=%s", (bn,))[0][0] == "admin")

# ══════════ M2-AC1 页面人数 = 明细实际行数 ══════════
bn1, resp = submit_until_built("QA-M2AC1")
wait_rows(bn1)
total1 = sql("select total from mail_batch where batch_no=%s", (bn1,))[0][0]
cnt1 = sql("""select count(*) from mail_recipient r join mail_batch b on b.id=r.batch_id
              where b.batch_no=%s""", (bn1,))[0][0]
check("M2-AC1 total = 明细行数（误差 0 行）", total1 == cnt1 and total1 > 0,
      f"total={total1} rows={cnt1}")

# ══════════ M2-AC2 三分类并集 + 5 单人（含重叠，需去重） ══════════
picked = [{"id": 1, "email": "sunny_xx@example.com"},
          {"id": 2, "email": "mia_lab@example.com"},
          {"id": 3, "email": "cherry_88@example.com"},
          {"id": 4, "email": "guest_0091@example.com"},
          {"id": 5, "email": "luna_moon@example.com"}]
code, est = api("POST", "/api/campaigns/estimate",
                {"segments": ["high", "mid", "low"], "pickedUsers": picked,
                 "excludeRules": {"unsubscribed": True, "internal": True}})
bn2, resp2 = submit_until_built("QA-M2AC2", segments=["high", "mid", "low"], pickedUsers=picked)
rows2 = wait_rows(bn2)
check("M2-AC2 明细行数 = 提交前估算 total（页面总数与之一致）",
      len(rows2) == est.get("total"), f"估算={est.get('total')} 明细={len(rows2)}")
check("M2-AC2 同一用户只一行（分类与单人重叠不重复计数）",
      len({r[0] for r in rows2}) == len(rows2), f"{len(rows2)} 行 / {len({r[0] for r in rows2})} 人")

# ══════════ M2-AC3 排除规则落成 SQL 条件 ══════════
bad = sql("""select count(*) from mail_recipient r join mail_batch b on b.id=r.batch_id
             join demo_users u on u.id=r.user_id
             where b.batch_no=%s and (u.unsubscribed or u.is_internal)""", (bn2,))[0][0]
check("M2-AC3 勾选排除后明细无退订/内部账号", bad == 0, bad)

# ══════════ M2-AC4 单人添加退订用户：勾选与不勾选都不投 ══════════
execsql("update demo_users set unsubscribed=true where id=6")
m2ac4 = {}
for label, excl in [("勾选排除", {"unsubscribed": True, "internal": True}),
                    ("不勾选排除", {"unsubscribed": False, "internal": False})]:
    code, resp = api("POST", "/api/campaigns",
                     campaign("QA-M2AC4-" + label, segments=[],
                              pickedUsers=[{"id": 6, "email": "alex_blue@example.com"}],
                              excludeRules=excl))
    b = resp.get("batchNo")
    wait_built(b)
    m2ac4[label] = wait_rows(b)
    if label == "不勾选排除":
        execsql("update demo_users set unsubscribed=false where id=6")
check("M2-AC4 勾选「排除已退订」→ 退订用户 0 行", len(m2ac4["勾选排除"]) == 0, m2ac4["勾选排除"])
check("M2-AC4 不勾选「排除已退订」→ 退订用户仍 0 行（页面不得提供绕过退订的开关）",
      len(m2ac4["不勾选排除"]) == 0, m2ac4["不勾选排除"])

# ══════════ M4-AC5 退订 token 篡改 ══════════
def token(uid, bid):
    sig = hmaclib.new(UNSUB_SECRET.encode(), f"{uid}:{bid}".encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(sig).decode().rstrip("=")


uid = sql("select id from demo_users where email='sunny_xx@example.com'")[0][0]
bid = sql("select id from mail_batch where batch_no=%s", (bn1,))[0][0]
code, page = api("GET", f"/api/unsubscribe?u={uid}&b={bid}&token={token(uid, bid)}")
body = page if isinstance(page, str) else json.dumps(page)
check("M4-AC5 合法签名链接展示确认退订页", code == "200" and "确认退订" in body, code)
code, page = api("GET", f"/api/unsubscribe?u={uid}&b={bid}&token=AAA-AAAA")
body = page if isinstance(page, str) else json.dumps(page)
check("M4-AC5 篡改 token → 「链接无效」", code == "200" and "链接无效" in body, code)
check("M4-AC5 篡改后未改动用户退订状态",
      sql("select unsubscribed from demo_users where id=%s", (uid,))[0][0] is False)

# ══════════ M6-AC1 相同参数重复提交 3 次 ══════════
payload = campaign("QA-M6AC1")
bns = []
for _ in range(3):
    _, resp = api("POST", "/api/campaigns", payload)
    bns.append(resp.get("batchNo"))
for _b in bns:
    wait_rows(_b)
# M6-AC1 的 AC 表写「不产生第 2 个批次号」，但 M6「做什么」正文写的是
# 「同一批次 (batch_id,user_id) 唯一，不产生第二行」，且 M6-AC3 要求 20 并发
# 产生 20 个不同批次号，交付方 verify.sh 也断言「重复提交生成新批次号」。
# 两处口径互斥，无法从文档判定哪条为准 → 记为需求歧义，不判通过也不判缺陷。
check("M6-AC1 同参数重复提交 3 次：批次号口径（需求歧义，待澄清）",
      len(set(bns)) == 1,
      f"实际产生 {len(set(bns))} 个批次号 {bns}；AC 表要求 1 个，正文/verify.sh/M6-AC3 口径要求允许多个 → 需求自相矛盾")
dup = sql("""select count(*) from (select batch_id, user_id from mail_recipient
             where batch_id in (select id from mail_batch where batch_no = any(%s))
             group by 1,2 having count(*)>1) t""", (bns,))[0][0]
check("M6-AC1 批次内 (batch,user) 明细不重复", dup == 0, dup)

# ══════════ M6-AC3 并发 20 提交 ══════════
conc = {}
lock = threading.Lock()


def one(i):
    r = subprocess.run(["curl", "-s", "-b", COOKIE, "-o", f"/tmp/qa-conc{i}.json",
                        "-w", "%{http_code}", "-X", "POST", BASE + "/api/campaigns",
                        "-H", "Content-Type: application/json",
                        "-d", json.dumps(campaign(f"QA-M6AC3-{i}", rate=100000))],
                       capture_output=True, text=True)
    try:
        d = json.loads(open(f"/tmp/qa-conc{i}.json").read())
    except Exception:
        d = {}
    with lock:
        conc[i] = (r.stdout, d.get("batchNo"), d.get("code"))


ts = [threading.Thread(target=one, args=(i,)) for i in range(20)]
[t.start() for t in ts]
[t.join() for t in ts]
codes = [v[0] for v in conc.values()]
cnos = [v[1] for v in conc.values()]
check("M6-AC3 并发 20 提交零失败（无唯一键冲突）",
      all(c == "200" for c in codes), {c: codes.count(c) for c in sorted(set(codes))})
check("M6-AC3 20 个互不相同的批次号",
      len(set(cnos)) == 20 and len(cnos) == 20, f"唯一 {len(set(cnos))} / 返回 {len(cnos)}")

# ══════════ M7-AC2 退订后即使不勾选排除也不投 ══════════
execsql("update demo_users set unsubscribed=true where id=6")
m7 = {}
for label, excl in [("勾选排除", {"unsubscribed": True, "internal": True}),
                    ("不勾选排除", {"unsubscribed": False, "internal": False})]:
    _, resp = api("POST", "/api/campaigns",
                  campaign("QA-M7AC2-" + label, segments=[],
                           pickedUsers=[{"id": 6, "email": "alex_blue@example.com"}],
                           excludeRules=excl))
    b = resp.get("batchNo")
    wait_built(b)
    m7[label] = wait_rows(b)
execsql("update demo_users set unsubscribed=false where id=6")
check("M7-AC2 退订后（勾选排除）明细无该用户", len(m7["勾选排除"]) == 0, m7["勾选排除"])
check("M7-AC2 退订后（不勾选排除）明细仍无该用户", len(m7["不勾选排除"]) == 0, m7["不勾选排除"])

# ══════════ M2-AC7 演示数据源开关可被运维核对 ══════════
# 评审 I-7 明确要求：匿名 /api/health 只回最小信息（status/dbOk/通道模式），
# 不得暴露 demoSourceAllowed / recipientSource / 数据库版本 / worker 细节；
# 诊断信息收敛到需登录的 /api/health/detail。所以这里断言两件事：
#   ① 匿名 health 不泄露 demoSourceAllowed；
#   ② 登录后 health/detail 能看到 demoSourceAllowed=true（运维核对能力没丢）。
code, health = api("GET", "/api/health")
check("M2-AC7 匿名 /api/health 不暴露 demoSourceAllowed（I-7 收敛）",
      isinstance(health, dict) and "demoSourceAllowed" not in health
      and "recipientSource" not in health and "database" not in health,
      health)

code, detail = api("GET", "/api/health/detail")
check("M2-AC7 登录后 /api/health/detail 显示演示数据源已开启（运维可核对）",
      code == "200" and isinstance(detail, dict) and detail.get("demoSourceAllowed") is True,
      detail.get("demoSourceAllowed") if isinstance(detail, dict) else detail)

# ══════════ 边界：超长文本应按字段校验拒绝，不得 500 ══════════
code, resp = api("POST", "/api/templates",
                 {"name": "QA-LONG-SUBJ", "type": "营销转化", "subject": "S" * 300,
                  "sender": "M <no-reply@example.com>", "enabled": True})
check("边界 subject 300 字（列长 255）→ 422 字段校验，不得 500",
      code in ("400", "422"), f"{code} {resp.get('code') if isinstance(resp, dict) else resp}")
code, resp = api("POST", "/api/templates",
                 {"name": "N" * 200, "type": "营销转化", "subject": "ok",
                  "sender": "M <no-reply@example.com>", "enabled": True})
check("边界 模板名 200 字（列长 128）→ 422 字段校验，不得 500",
      code in ("400", "422"), f"{code} {resp.get('code') if isinstance(resp, dict) else resp}")

# ══════════ 边界：空选择 / 未知分类 / 定时缺时间 / rate=0 / HTML 注入 ══════════
code, _ = api("POST", "/api/campaigns", campaign("QA-EMPTY", segments=[], pickedUsers=[]))
check("边界 未选分类且未选单人 → 422", code == "422", code)

code, resp = api("POST", "/api/campaigns", campaign("QA-UNKNOWN", segments=["nope"]))
if code == "200":
    b = resp.get("batchNo")
    # 构建是异步的：等它把 build_status 落成 failed（回写本身也是被测行为）。
    # 注意存在 P1 竞态（见报告 P1），构建可能永久停在 building，等待会超时并如实记录。
    st = wait_built(b, timeout=25, expect_fail=True)
    st_row = sql("select status, build_status, coalesce(last_error,'') "
                 "from mail_batch where batch_no=%s", (b,))[0]
    check("边界 未知分类 → 构建失败并回写 build_status=failed + 明确原因",
          st == "failed" and st_row[2], f"批次 {b} → {st_row}")
    check("边界 未知分类的批次不得永久停留在 building（P1 卡死风险）",
          st != "building", f"batch {b} build_status={st}")
else:
    check("边界 未知分类在提交阶段被拒", code in ("400", "422"), code)

code, _ = api("POST", "/api/campaigns", campaign("QA-SCHED", scheduleType="scheduled"))
check("边界 定时发送缺 scheduledAt → 422", code == "422", code)
code, _ = api("POST", "/api/campaigns", campaign("QA-RATE0", rate=0))
check("边界 rate=0 → 422", code == "422", code)

xss = '<img src=x onerror=alert(1)><script>alert(2)</script>'
code, resp = api("POST", "/api/campaigns",
                 campaign("QA-XSS", subject=xss,
                          blocks=[{"type": "brand", "id": "b", "on": True, "order": 0,
                                   "brandName": xss, "title": xss},
                                  {"type": "footer", "id": "f", "on": True, "order": 99,
                                   "copyright": "c", "unsubscribeText": "退订",
                                   "privacyUrl": "https://e.com"}]))
bxs = resp.get("batchNo") if isinstance(resp, dict) else None
if bxs:
    wait_terminal(bxs, timeout=20)
    html = sql("select rendered_html from mail_batch where batch_no=%s", (bxs,))[0][0] or ""
    # 关注的是「有没有可执行的原始标签」：转义后的 &lt;img ... &gt; 是安全的
    raw_script = "<script" in html.lower()
    raw_img = "<img" in html.lower()
    check("边界 主题/品牌名中的 HTML 注入被转义（快照内无可执行原始标签）",
          not raw_script and not raw_img,
          f"raw_script={raw_script} raw_img={raw_img}")
else:
    check("边界 XSS 载荷被受理（无 5xx）", code in ("200", "422"), code)

# ══════════ 脱敏：明细接口与详情接口不得返回完整邮箱（S3-AC3） ══════════
_, page = api("GET", f"/api/campaigns/{bn1}/recipients?page=1&size=20")
raw = open("/tmp/qa-be-resp.json").read()
check("脱敏 明细接口返回 a***@ 形式，无完整邮箱",
      "sunny_xx@example.com" not in raw and "***@" in raw)

# ══════════ 汇总 ══════════
ok_n = sum(1 for _, ok, _ in results if ok)

print("\n" + "=" * 70)
print(f"BACKEND_SUITE  {ok_n}/{len(results)} passed   failed={len(results)-ok_n}")
for n, ok, d in results:
    if not ok:
        print(f"  FAILED  {n}  |  {d}")
if P1_HITS:
    print(f"  P1 构建竞态命中 {len(P1_HITS)} 次（本套内已重提并继续，缺陷单独计入报告）：")
    for bn, why in P1_HITS[:6]:
        print(f"    {bn}  {why}")
print("=" * 70)
sys.exit(0 if ok_n == len(results) else 1)