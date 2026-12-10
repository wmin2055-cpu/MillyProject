#!/usr/bin/env python3
"""最小 SMTP 收信桩：用于 M5-AC2（非法地址）与 M5-AC1（可重试错误）的故障注入。

Python 3.13 已移除 smtpd 模块，aiosmtpd 未安装，因此这里手写最小 SMTP 会话。
行为：
  - RCPT TO 命中 --reject <addr> → 550 5.1.1（不可重试，M5-AC2）
  - RCPT TO 命中 --temp <addr>  → 451 4.3.0（可重试，M5-AC1）
  - RCPT TO 命中 --temp-once <addr> → 首次 451、之后 250（验证「先失败后成功」的计数与终态）
  - --reject-all → 所有 RCPT 都回 550，用于构造整批失败
  - --temp-fail → 所有 RCPT 都回 451
  - 其余收件人：DATA 后回 250，并把报文追加到 --log

用法：python3 smtp_sink.py [--port 2525] [--reject abc@] [--temp-fail] [--log /tmp/smtp-sink.log]
"""
import argparse
import socket
import socketserver
import sys
import threading

ap = argparse.ArgumentParser()
ap.add_argument("--port", type=int, default=2525)
ap.add_argument("--host", default="127.0.0.1")
ap.add_argument("--reject", action="append", default=[])
ap.add_argument("--temp", action="append", default=[])
ap.add_argument("--temp-once", action="append", default=[])
ap.add_argument("--reject-all", action="store_true")
ap.add_argument("--temp-fail", action="store_true")
ap.add_argument("--log", default="/tmp/smtp-sink.log")
args = ap.parse_args()

lock = threading.Lock()
once_seen = set()   # --temp-once 命中过的地址（只失败一次）


def record(line):
    with lock:
        with open(args.log, "a") as f:
            f.write(line + "\n")
    print(line, flush=True)


class Handler(socketserver.StreamRequestHandler):
    def reply(self, text):
        self.wfile.write((text + "\r\n").encode())
        self.wfile.flush()

    def handle(self):
        self.reply("220 sink.local ESMTP QA sink")
        rcpt = None
        while True:
            line = self.rfile.readline()
            if not line:
                return
            cmd = line.decode("utf-8", "replace").strip()
            upper = cmd.upper()
            if upper.startswith("EHLO") or upper.startswith("HELO"):
                self.reply("250-sink.local")
                self.reply("250 OK")
            elif upper.startswith("MAIL FROM"):
                self.reply("250 OK")
            elif upper.startswith("RCPT TO"):
                addr = cmd.split(":", 1)[1].strip().strip("<>").strip()
                rcpt = addr
                if args.reject_all:
                    record(f"RCPT {addr} -> 550 reject-all")
                    self.reply("550 5.1.1 mailbox unavailable")
                elif any(r.lower() in addr.lower() for r in args.reject):
                    record(f"RCPT {addr} -> 550 invalid")
                    self.reply("550 5.1.1 recipient address rejected")
                elif any(r.lower() in addr.lower() for r in args.temp_once) and addr not in once_seen:
                    once_seen.add(addr)
                    record(f"RCPT {addr} -> 451 temp-once (first)")
                    self.reply("451 4.3.0 try again later")
                elif any(r.lower() in addr.lower() for r in args.temp):
                    record(f"RCPT {addr} -> 451 temp")
                    self.reply("451 4.3.0 try again later")
                elif args.temp_fail:
                    record(f"RCPT {addr} -> 451 temp")
                    self.reply("451 4.3.0 try again later")
                else:
                    record(f"RCPT {addr} -> 250")
                    self.reply("250 OK")
            elif upper == "DATA":
                self.reply("354 end with <CRLF>.<CRLF>")
                buf = []
                while True:
                    l = self.rfile.readline()
                    if not l or l.strip() == b".":
                        break
                    buf.append(l.decode("utf-8", "replace"))
                record(f"DATA {rcpt} {len(''.join(buf))} bytes")
                self.reply("250 2.0.0 queued")
            elif upper.startswith("QUIT"):
                self.reply("221 bye")
                return
            elif upper.startswith("RSET"):
                rcpt = None
                self.reply("250 OK")
            else:
                self.reply("250 OK")


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


if __name__ == "__main__":
    open(args.log, "w").close()
    srv = Server((args.host, args.port), Handler)
    print(f"smtp sink listening on {args.host}:{args.port}", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        sys.exit(0)
