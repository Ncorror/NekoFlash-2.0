"""Defensive HTTPS acceptance tests for the terminal's real wget entrypoint.

Uses only a private loopback endpoint and a freshly-generated dummy CA, never
the public network or system trust store. Supply the actual candidate executable
and applet arguments after --. TRUSTED_CA expands to the fixture's CA file.
Example (GNU wget is useful ONLY as a harness self-test):
  python3 tests/check_p1_qa_wget.py -- wget --ca-certificate=TRUSTED_CA
"""
import argparse
import datetime
from http.server import BaseHTTPRequestHandler, HTTPServer
import os
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading


def run(cmd, d):
    subprocess.run(cmd, check=True, cwd=d, capture_output=True, timeout=15)


def pki(d):
    def openssl(*cmd):
        run(["openssl", *cmd], d)
    openssl("req", "-new", "-nodes", "-x509", "-newkey", "rsa:2048", "-keyout", "ca.key",
            "-out", "ca.pem", "-days", "4", "-subj", "/CN=QA ephemeral CA",
            "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign")
    openssl("req", "-new", "-nodes", "-newkey", "rsa:2048", "-keyout", "server.key",
            "-out", "server.csr", "-subj", "/CN=qa fixture")
    # Keep one issuer/key for trust, bad-name and expired cases, varying one
    # property at a time. Never use a permissive SSLContext in the client.
    (d / "index").write_text("")
    (d / "serial").write_text("01\n")
    (d / "issued").mkdir()
    (d / "ca.cnf").write_text("""[ca]
default_ca = ca1
[ca1]
database = index
new_certs_dir = issued
serial = serial
private_key = ca.key
certificate = ca.pem
default_md = sha256
policy = names
unique_subject = no
[names]
commonName = supplied
""")
    now = datetime.datetime.now(datetime.timezone.utc)
    def stamp(n):
        return (now + datetime.timedelta(days=n)).strftime("%Y%m%d%H%M%SZ")
    for name, san, start, end in [("trusted", "IP:127.0.0.1",-1,3),
                                 ("mismatch","DNS:qa-only.invalid",-1,3),
                                 ("expired","IP:127.0.0.1",-3,-1)]:
        (d / "extensions").write_text(f"[leaf]\nbasicConstraints=critical,CA:FALSE\n"
            f"extendedKeyUsage=serverAuth\nkeyUsage=digitalSignature,keyEncipherment\nsubjectAltName={san}\n")
        openssl("ca","-batch","-notext","-config","ca.cnf","-extfile","extensions","-extensions","leaf",
                "-startdate",stamp(start),"-enddate",stamp(end),"-in","server.csr","-out",name+".pem")
    openssl("req","-new","-x509","-key","server.key","-days","2","-subj","/CN=private untrusted",
            "-addext","subjectAltName=IP:127.0.0.1","-out","unknown.pem")


def verify(argv, cert_var, d):
    pki(d)
    payload = b"QA dummy body: " + os.urandom(24).hex().encode() + b"\n"
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.server.received.append(self.path)
            self.send_response(200); self.send_header("Content-Length", str(len(payload))); self.end_headers()
            self.wfile.write(payload)
        def handle(self):
            try: super().handle()
            except (ConnectionResetError, BrokenPipeError, ssl.SSLError):
                pass  # peer intentionally rejected a dummy test certificate
        def log_message(self, *_): pass
    errors = []
    for case in ("trusted","unknown","mismatch","expired"):
        with HTTPServer(("127.0.0.1",0), Handler) as srv:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(d / (case + ".pem"), d / "server.key")
            srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
            srv.received = []
            worker = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval":0.02}, daemon=True)
            worker.start()
            env = dict(os.environ, NO_PROXY="*", no_proxy="*")
            for key in ("http_proxy","https_proxy","HTTP_PROXY","HTTPS_PROXY","ALL_PROXY","all_proxy"):
                env.pop(key, None)
            env[cert_var] = str(d / "ca.pem")
            try:
                cmd = [s.replace("TRUSTED_CA",str(d / "ca.pem")) for s in argv]
                file = d / ("result-" + case)
                got = subprocess.run(cmd + ["-O", str(file), f"https://127.0.0.1:{srv.server_port}/dummy"],
                                     cwd=d, env=env, capture_output=True, timeout=10)
                content = file.read_bytes() if file.exists() else b''
                if case == "trusted":
                    ok = got.returncode == 0 and content == payload and srv.received == ["/dummy"]
                else:
                    ok = got.returncode > 0 and not srv.received and payload not in content
                print(f"{'PASS' if ok else 'FAIL'} {case}: exit={got.returncode}, requests={len(srv.received)}")
                if not ok: errors.append(case)
            finally: srv.shutdown(); worker.join(1)
    if errors: raise SystemExit("Failed: " + ", ".join(errors))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--trust-env",default="SSL_CERT_FILE")
    ap.add_argument("command",nargs=argparse.REMAINDER)
    args = ap.parse_args()
    cmd = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not cmd: ap.error("provide the real candidate wget command after --")
    with tempfile.TemporaryDirectory() as t: verify(cmd,args.trust_env,Path(t))
