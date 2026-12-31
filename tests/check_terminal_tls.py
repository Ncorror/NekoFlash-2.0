#!/usr/bin/env python3
"""Exercise the actual packaged BusyBox/helper pair with local HTTP/TLS fixtures.
OpenSSL CLI issues ephemeral test certificates only. wget gets an empty PATH.
"""
import contextlib
import http.server
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading

BODY = b"NekoFlash verified transport\n" * 2048


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        self.server.requests.append(self.path)
        if self.path == "/redirect":
            self.send_response(302)
            self.send_header("Location", self.server.redirect)
            self.end_headers()
        elif self.path.startswith("/eof") or self.path == "/short":
            self.send_response(200)
            if self.path == "/short":
                self.send_header("Content-Length", str(len(BODY)))
            self.end_headers()
            self.wfile.write(b"partial" if self.path != "/eof-clean" else BODY)
            if self.path == "/eof-clean":
                # unwrap sends close_notify then waits for the client's reply.
                self.connection.settimeout(4)
                self.connection.unwrap()
        else:
            self.send_response(200)
            self.send_header("Content-Length", str(len(BODY)))
            self.end_headers()
            self.wfile.write(BODY)

    def do_POST(self):
        if self.rfile.read(int(self.headers["Content-Length"])) != b"hello":
            self.send_error(400)
        else:
            self.do_GET()


def certificates(work):
    def openssl(*args):
        subprocess.run(["openssl", *args], cwd=work, capture_output=True, check=True)

    def self_signed(name):
        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-subj", f"/CN={name}", "-keyout", name + ".key", "-out", name + ".pem",
                "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign")

    self_signed("root")
    self_signed("other")
    # Matching name, server EKU and validity: distrust is the only issue.
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
            "-subj", "/CN=localhost", "-keyout", "self.key", "-out", "self.pem",
            "-addext", "basicConstraints=critical,CA:false",
            "-addext", "extendedKeyUsage=serverAuth", "-addext", "subjectAltName=IP:127.0.0.1")
    for ca in ("root", "other"):
        (work / (ca + ".index")).touch()
        (work / (ca + ".serial")).write_text("01\n")
    for name, ca, san in (("valid", "root", "DNS:localhost,IP:127.0.0.1,IP:::1"),
                          ("wrong", "root", "DNS:wrong.invalid"),
                          ("expired", "root", "IP:127.0.0.1"),
                          ("unknown", "other", "IP:127.0.0.1")):
        (work / "ca.conf").write_text(f"""[ca]
default_ca = issues
[issues]
database = {ca}.index
serial = {ca}.serial
new_certs_dir = .
certificate = {ca}.pem
private_key = {ca}.key
default_md = sha256
default_days = 1
policy = names
[names]
commonName = supplied
[leaf]
basicConstraints = critical,CA:false
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = serverAuth
subjectAltName = {san}
""")
        openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", f"/CN={name}",
                "-keyout", name + ".key", "-out", name + ".csr")
        dates = ["-startdate", "200101000000Z", "-enddate", "200102000000Z"] if name == "expired" else []
        openssl("ca", "-batch", "-notext", "-config", "ca.conf", "-extensions", "leaf", *dates,
                "-in", name + ".csr", "-out", name + ".pem")


@contextlib.contextmanager
def serving(work, cert, ipv6=False):
    class Server(http.server.ThreadingHTTPServer):
        address_family = socket.AF_INET6 if ipv6 else socket.AF_INET

        def handle_error(self, request, address):
            if not isinstance(sys.exc_info()[1], (BrokenPipeError, ConnectionResetError, ssl.SSLError)):
                super().handle_error(request, address)

    with Server(("::1" if ipv6 else "127.0.0.1", 0), Handler) as httpd:
        httpd.requests, httpd.sni = [], []
        if cert:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(work / (cert + ".pem"), work / (cert + ".key"))
            ctx.set_servername_callback(lambda sock, name, ctx: httpd.sni.append(name))
            httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
        worker = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": .03}, daemon=True)
        worker.start()
        try:
            yield httpd, httpd.server_address[1]
        finally:
            httpd.shutdown()
            worker.join()


def run(binary):
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        certificates(work)
        box = work / "busybox"
        box.symlink_to(binary.resolve())
        env = {"PATH": tmp, "NEKO_TLS_CA_FILE": str(work / "root.pem")}

        def probe(url, success, *args, environment=env, marker=None, executable=box, partial=b""):
            result = subprocess.run([executable, "wget", "-T", "4", "-O", "-", *args, url], env=environment,
                                    capture_output=True, timeout=8)
            assert result.returncode == (0 if success else 1), (url, result.returncode, result.stderr)
            assert result.stdout == (BODY if success else partial), (url, len(result.stdout), result.stderr)
            if marker:
                assert marker.lower() in result.stderr.lower(), result.stderr
            print("PASS", url, "verified body" if success else "refused")

        with serving(work, None) as (_, port):
            probe(f"http://127.0.0.1:{port}/", True)
        with serving(work, "valid") as (server, port):
            ip = f"https://127.0.0.1:{port}/"
            probe(ip, True, "--post-data", "hello")
            assert server.sni[-1] is None
            probe(f"https://localhost:{port}/", True)
            assert server.sni[-1] == "localhost"
            probe(ip, False, environment={"PATH": tmp}, marker=b"CA store")
            probe(ip, False, environment={**env, "NEKO_TLS_CA_FILE": str(work / "absent")}, marker=b"CA store")
            probe(ip, False, "--no-check-certificate", marker=b"verification")
            detached = work / "no-helper" / "busybox"
            detached.parent.mkdir()
            shutil.copy2(binary, detached)
            probe(ip, False, executable=detached, marker=b"cannot start packaged TLS")
            assert server.requests == ["/", "/"]
            probe(ip + "short", False, partial=b"partial")
            probe(ip + "eof-clean", True)
            probe(ip + "eof-abrupt", False, partial=b"partial", marker=b"incomplete TLS response")
            with serving(work, None) as (insecure, other_port):
                server.redirect = f"http://127.0.0.1:{other_port}/"
                probe(ip + "redirect", False, marker=b"insecure TLS redirect")
                assert not insecure.requests
        if socket.has_ipv6:
            try:
                with socket.socket(socket.AF_INET6) as check:
                    check.bind(("::1", 0))
            except OSError:
                print("SKIP IPv6: no IPv6 loopback")
            else:
                with serving(work, "valid", ipv6=True) as (_, port):
                    probe(f"https://[::1]:{port}/", True)

        for cert in ("wrong", "expired", "unknown", "self"):
            with serving(work, cert) as (server, port):
                url = f"https://127.0.0.1:{port}/"
                probe(url, False, marker=b"tls handshake failed")
                if cert == "wrong":
                    probe(f"https://localhost:{port}/", False, marker=b"tls handshake failed")
                    with serving(work, None) as (redirect, other_port):
                        redirect.redirect = url
                        probe(f"http://127.0.0.1:{other_port}/redirect", False)
                assert not server.requests, "rejected peer received HTTP data"

        with serving(work, None) as (proxy, port):
            probe("https://127.0.0.1/path", False, environment={**env, "http_proxy": f"http://127.0.0.1:{port}"},
                  marker=b"direct connection")
            assert not proxy.requests


if __name__ == "__main__":
    run(Path(sys.argv[1]))
