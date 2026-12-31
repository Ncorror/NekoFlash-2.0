"""Build standalone Android terminal executables on Linux x86_64."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
from concurrent.futures import ThreadPoolExecutor

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build/terminal-tools"
CACHE = OUT / "downloads"
LICENSES = OUT / "assets/licenses/terminal"
SOURCE = OUT / "terminal-tools-source.tar.gz"
TRANSPORT = ROOT / "vendor/terminal/wget-transport.inc"
TLS_MAIN = ROOT / "vendor/terminal/nc-wget-main.inc"
TLS_TEST = ROOT / "tests/check_terminal_tls.py"
INPUTS = [Path(__file__).resolve(), TRANSPORT, TLS_MAIN, TLS_TEST]
TARGETS = {
    "arm64-v8a": ("aarch64-unknown-linux-musl", "7bf54ef24ecbca3f418e6b74ddc055e3a23b2cbf31ffc0b9a25775189df344ad"),
    "armeabi-v7a": ("armv7-unknown-linux-musleabi", "1aa25d8a87ce58256568a8527d545d232f8ec08c7e5741a90bf5171920d95e97"),
    "x86": ("i686-unknown-linux-musl", "d433bfbe9e5f7daea61e76fbe5ba28050750ec853cc69a2311fe3479ec3f7f34"),
    "x86_64": ("x86_64-unknown-linux-musl", "faeaf3c7c377cb4351490988d9a1c8fed7d403a5b8066e5103af5d4dd96450fe"),
}
SDK = "https://github.com/cross-tools/musl-cross/releases/download/20261001/"
CONFIGS = {"busybox.config": "busybox-1.38.0/.config",
           "bash-config.h": "bash-5.2.37/config.h", "libressl-crypto-Makefile": "libressl-4.4.1/crypto/Makefile"}
SOURCES = {
    # OpenBSD release digest: https://cdn.openbsd.org/pub/OpenBSD/LibreSSL/SHA256
    "libressl-4.4.1.tar.gz": ("290cdf1b53c086255dc302f118b98602a444e9ae6d11e9bfdd8c9b1b60aa3a22",
                              "https://cdn.openbsd.org/pub/OpenBSD/LibreSSL/"),
    "bash-5.2.37.tar.gz": ("9599b22ecd1d5787ad7d3b7bf0c59f312b3396d1e281175dd1f8a4014da621ff",
                           "https://mirrors.kernel.org/gnu/bash/", "https://ftp.gnu.org/gnu/bash/"),
    "busybox-1.38.0.tar.bz2": ("34f9ea6ff8636f2c9241153b9114eefa9e65674a45318ae1ef95bb5f31c53bb2",
                               "https://busybox.net/downloads/", "https://sources.buildroot.net/busybox/"),
    "musl-1.2.6.tar.gz": ("d585fd3b613c66151fc3249e8ed44f77020cb5e6c1e635a616d3f9f82460512a",
                          "https://musl.libc.org/releases/", "https://sources.buildroot.net/musl/"),
}


def fetch(name, expected, *mirrors):
    dest = CACHE / name
    for url in mirrors:
        if dest.exists() and hashlib.sha256(dest.read_bytes()).hexdigest() == expected:
            return dest
        tmp = dest.with_suffix(".part")
        if subprocess.call(["curl", "-fsSL", "--retry", "2", "--max-time", "180",
                            url + name, "-o", tmp]) == 0 and hashlib.sha256(tmp.read_bytes()).hexdigest() == expected:
            tmp.replace(dest)
            return dest
    raise RuntimeError(f"No verified download for {name}")


def android_libc(libc):
    # Select musl's existing modern Linux implementations on every ABI, as
    # Android apps use openat/fstatat/clone/pipe2 rather than legacy calls.
    def patch(name, before, after):
        path = libc / "src" / name
        data = path.read_text()
        assert before in data, name
        path.write_text(data.replace(before, after, 1))

    old = """open stat lstat access link unlink mkdir rmdir readlink symlink
             chmod chown lchown rename mknod fork pipe dup2 select poll accept""".split()
    patch("internal/syscall.h", "#ifndef SYS_accept",
          "".join("#undef SYS_" + name + "\n" for name in old) + "#ifndef SYS_accept")
    # Use the API 26 Linux interfaces directly, including on 32-bit phones.
    patch("stat/fstatat.c", "if (sizeof((struct kstat){0}.st_atime_sec) < sizeof(time_t))", "if (0)")
    patch("time/clock_gettime.c", "if (sizeof(time_t) > 4)", "if (SYS_clock_gettime == SYS_clock_gettime64)")
    patch("unistd/faccessat.c", "if (flag) {", "if (0) {")
    patch("stat/fchmodat.c", "int ret = __syscall(SYS_fchmodat2, fd, path, mode, flag);", "int ret = -ENOSYS;")
    patch("network/resolvconf.c", 'f = __fopen_rb_ca("/etc/resolv.conf",',
          'const char *config = getenv("NEKO_RESOLV_CONF");\n\tf = __fopen_rb_ca(config ? config : "/etc/resolv.conf",')


def android_busybox(box):
    # All local edits are against the SHA-verified upstream release.
    ns = box / "networking/nslookup.c"
    text = ns.read_text()
    old = 'resolv = fopen_for_read("/etc/resolv.conf");'
    assert text.count(old) == 1
    ns.write_text(text.replace(old,
        'const char *config = getenv("NEKO_RESOLV_CONF");\n'
        '\tresolv = fopen_for_read(config ? config : "/etc/resolv.conf");'))
    wget = box / "networking/wget.c"
    src = wget.read_text()
    # Preserve the 1026 vfork fix in the upstream external-helper branch as
    # well, although that branch is never compiled in this configuration.
    old = "child_failed = 1;\n\t\txfunc_die();"
    assert src.count(old) == 1
    src = src.replace(old, "child_failed = 1;\n\t\t_exit(1);")
    i = src.index("static void spawn_ssl_client(")
    j = src.index("\n}\n#endif", i) + 2
    src = src[:i] + TRANSPORT.read_text() + src[j:]
    # The external openssl PATH lookup is compiled out. Guard against an
    # upstream configuration change bringing the unauthenticated path back.
    src = src.replace("#define SSL_SUPPORTED", "#if ENABLE_FEATURE_WGET_OPENSSL || !ENABLE_FEATURE_WGET_HTTPS\n"
                      '#error "NekoFlash wget requires its packaged TLS helper only"\n#endif\n'
                      "#define SSL_SUPPORTED", 1)
    # BusyBox does not tunnel TLS through its HTTP proxy. Never send an
    # https URL, credentials or body to it in plaintext (including redirects).
    src = src.replace(" establish_session:\n", " establish_session:\n"
        "\tif (use_proxy && (target.protocol == P_HTTPS || target.protocol == P_FTPS))\n"
        '\t\tbb_simple_error_msg_and_die("TLS requires a direct connection (-Y off)");\n', 1)
    src = src.replace('if (ftpcmd("PROT P", NULL, sfp) == 200)\n\t\t\tspawn_ssl_client',
        'if (ftpcmd("PROT P", NULL, sfp) != 200)\n'
        '\t\t\tbb_simple_error_msg_and_die("FTPS server refused private data channel");\n'
        '\t\tspawn_ssl_client', 1)
    src = src.replace("struct globals {", "struct globals {\n\tpid_t tls_child;", 1)
    src = src.replace(" establish_session:\n", " establish_session:\n\tG.tls_child = 0;\n", 1)
    src = src.replace("parse_url(str, &target);",
        "bool secure = target.protocol == P_HTTPS || target.protocol == P_FTPS;\n"
        "\t\t\t\t\tparse_url(str, &target);\n"
        "\t\t\t\t\tif (secure && target.protocol != P_HTTPS && target.protocol != P_FTPS)\n"
        '\t\t\t\t\t\tbb_simple_error_msg_and_die("refusing insecure TLS redirect");', 1)
    # A content-length/chunk terminator defines a complete, authenticated
    # entity. When only EOF delimits it, require a clean TLS close_notify.
    src = src.replace("retrieve_file_data(dfp);",
        "bool tls_delimits = G.tls_child && !G.got_clen && !G.chunked;\n"
        "\t\tretrieve_file_data(dfp);\n"
        "\t\tif (tls_delimits && wait4pid(G.tls_child) != 0)\n"
        '\t\t\tbb_simple_error_msg_and_die("incomplete TLS response");', 1)
    wget.write_text(src)


def check_network(binary):
    # Exercise the actual x86_64 build without external DNS or openssl.
    import socket
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        box = Path(tmp) / "busybox"
        box.symlink_to(binary.resolve())
        conf = Path(tmp) / "resolv.conf"
        conf.write_text("nameserver 127.0.0.2\n")
        env = {"PATH": tmp, "NEKO_RESOLV_CONF": str(conf)}
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as dns:
            dns.bind(("127.0.0.2", 0))
            dns.settimeout(4)
            port = dns.getsockname()[1]
            with subprocess.Popen([box, "nslookup", "-type=A", f"-port={port}", "probe.invalid"],
                                  env=env, stdout=subprocess.PIPE) as proc:
                try:
                    query, peer = dns.recvfrom(1024)
                    # Return one A record for the original question.
                    header = query[:2] + bytes.fromhex("8180 0001 0001 0000 0000")
                    answer = bytes.fromhex("c00c 0001 0001 0000003c 0004 7f00002a")
                    dns.sendto(header + query[12:] + answer, peer)
                    output, _ = proc.communicate(timeout=4)
                    if proc.returncode or b"127.0.0.42" not in output:
                        raise RuntimeError(f"nslookup failed: {output!r}")
                finally:
                    if proc.poll() is None:
                        proc.kill()
        # A bound, non-listening TCP port must yield a normal error, not SIGSEGV.
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            url = f"https://127.0.0.1:{sock.getsockname()[1]}/"
            result = subprocess.run([box, "wget", "-T", "2", "-O", "/dev/null", url],
                                    env=env, capture_output=True, timeout=5)
            if result.returncode != 1 or b"can't connect" not in result.stderr:
                raise RuntimeError(f"wget fallback: {result.returncode} {result.stderr!r}")


def build(abi):
    target, digest = TARGETS[abi]
    work = OUT / abi
    dest = OUT / "jniLibs" / abi
    dest.mkdir(parents=True, exist_ok=True)
    if work.is_symlink():
        raise ValueError(f"Refusing a linked ABI build directory: {work}")
    if work.exists():
        # The pinned SDK tarball contains read-only directories. A non-root
        # rebuild must clear only this dedicated ABI tree, not mask failures.
        for folder, _, _ in os.walk(work, followlinks=False):
            os.chmod(folder, os.stat(folder).st_mode | 0o700)
        shutil.rmtree(work)
    work.mkdir()
    print("Building", abi, flush=True)
    sdk = fetch(target + ".tar.xz", digest, SDK)
    for archive in [sdk, *[CACHE / name for name in SOURCES]]:
        subprocess.run(["tar", "-xf", archive, "-C", work], check=True)
    prefix = str(work / target / "bin" / target) + "-"
    with (OUT / (abi + ".log")).open("w") as log:
        def run(path, *args, **kwargs):
            result = subprocess.run(args, cwd=path, stdout=log, stderr=subprocess.STDOUT, **kwargs)
            if result.returncode:
                log.flush()
                errors = [line for line in (OUT / (abi + ".log")).read_text(errors="replace").splitlines() if "error:" in line]
                print(errors[:6], flush=True)
                print((OUT / (abi + ".log")).read_text(errors="replace")[-6000:], flush=True)
                result.check_returncode()

        libc = work / "musl-1.2.6"
        android_libc(libc)
        run(libc, "./configure", "--target=" + target, "--disable-shared",
            env=dict(os.environ, CC=prefix+"gcc", CROSS_COMPILE=prefix))
        run(libc, "make", "-j2", "lib/libc.a")
        # Keep the SDK read-only. GCC searches explicit library paths first.
        library = work / "android-lib"
        library.mkdir()
        shutil.copyfile(libc / "lib/libc.a", library / "libc.a")
        bash = work / "bash-5.2.37"
        # Bash 5.2's bundled termcap calls write() without its POSIX declaration.
        tparam = bash / "lib/termcap/tparam.c"
        tparam.write_bytes(b"/* NekoFlash 2026-12-27: declare write for GCC 15+. */\n#include <unistd.h>\n" + tparam.read_bytes())
        flags = f"-L{library} -Wl,-z,max-page-size=16384"
        run(bash, "./configure", "--build=x86_64-pc-linux-gnu", "--host=" + target,
            "--enable-static-link", "--disable-nls", "--without-bash-malloc",
            env=dict(os.environ, CC=prefix+"gcc", AR=prefix+"ar", RANLIB=prefix+"ranlib",
                     CC_FOR_BUILD="gcc", CFLAGS="-Os -std=gnu17 -fcommon", LDFLAGS="-static " + flags,
                     bash_cv_getcwd_malloc="yes", bash_cv_func_sigsetjmp="present"))
        run(bash, "make", "-j2", "CC_FOR_BUILD=gcc -std=gnu17", "CFLAGS_FOR_BUILD=-O2 -std=gnu17", "bash")
        ssl = work / "libressl-4.4.1"
        nc = ssl / "apps/nc/netcat.c"
        src = nc.read_text()
        i = src.index("int\nmain(int argc, char *argv[])")
        j = src.index("\n}\n", i) + 2
        src = src[:i] + TLS_MAIN.read_text() + src[j:]
        marker = "/* eof on net in - remove from pfd */\n\t\t\tif (ret == 0) {"
        assert src.count(marker) == 1
        nc.write_text(src.replace(marker, marker + "\n\t\t\t\tsaw_tls_eof = 1;"))
        run(ssl, "./configure", "--build=x86_64-pc-linux-gnu", "--host=" + target,
            "--disable-shared", "--enable-static", "--disable-tests", "--enable-nc",
            env=dict(os.environ, CC=prefix+"gcc", AR=prefix+"ar", RANLIB=prefix+"ranlib",
                     CFLAGS="-Os -ffunction-sections -fdata-sections", LDFLAGS="-static -Wl,--gc-sections " + flags))
        for subdir in ("include", "crypto", "ssl", "tls", "apps/nc"):
            run(ssl / subdir, "make", "-j4")
        box = work / "busybox-1.38.0"
        android_busybox(box)
        make = ["make", "CROSS_COMPILE=" + prefix]
        run(box, *make, "defconfig")
        cfg = box / ".config"
        config = cfg.read_text().replace("# CONFIG_STATIC is not set", "CONFIG_STATIC=y")
        for option in ("TC", "WERROR", "FEATURE_SUID", "PIE", "FEATURE_WGET_OPENSSL"):
            config = config.replace(f"CONFIG_{option}=y", f"# CONFIG_{option} is not set")
        cfg.write_text(config)
        run(box, *make, "oldconfig", input=b"\n" * 2048)
        run(box, *make, "-j2", "EXTRA_CFLAGS=-std=gnu17 -Wno-error=implicit-function-declaration", "EXTRA_LDFLAGS=" + flags)
        for directory, exe, name in ((bash, "bash", "bash"), (box, "busybox", "busybox"),
                                     (ssl / "apps/nc", "nc", "tls")):
            binary = dest / ("libneko_" + name + ".so")
            run(directory, prefix+"strip", "-o", binary, exe)
            binary.chmod(0o755)
            headers = subprocess.check_output(["readelf", "-lW", binary], text=True)
            if "INTERP" in headers or not any("LOAD " in row for row in headers.splitlines()):
                raise RuntimeError(f"Expected a standalone executable: {binary}")
            if any(int(row.split()[-1], 16) < 16384 for row in headers.splitlines() if "LOAD " in row):
                raise RuntimeError(f"Bad segment alignment: {binary}")
            print(abi, name, binary.stat().st_size, flush=True)


def main():
    CACHE.mkdir(parents=True, exist_ok=True)
    LICENSES.mkdir(parents=True, exist_ok=True)
    stamp = OUT / "inputs.sha256"
    key = hashlib.sha256(b"".join(p.read_bytes() for p in INPUTS)).hexdigest()
    outputs = [OUT / "jniLibs" / abi / f"libneko_{tool}.so" for abi in TARGETS for tool in ("bash", "busybox", "tls")]
    if stamp.exists() and stamp.read_text() == key and SOURCE.exists() and all(p.exists() for p in outputs):
        return
    stamp.unlink(missing_ok=True)
    for name, args in SOURCES.items():
        archive = fetch(name, *args)
        directory = name.split(".tar.")[0]
        license_name = "COPYRIGHT" if name.startswith("musl") else "LICENSE" if name.startswith("busybox") else "COPYING"
        with tarfile.open(archive) as src:
            (LICENSES / (directory + ".txt")).write_bytes(src.extractfile(directory + "/" + license_name).read())
            if name.startswith("libressl"):
                # The nc(1) frontend and its compatibility code carry notices
                # in individual source headers in addition to LibreSSL COPYING.
                notices = bytearray()
                for member in src.getmembers():
                    if (member.name.startswith(directory + "/apps/nc/") and
                            member.name.endswith((".c", ".h")) and member.isfile()):
                        content = src.extractfile(member).read()
                        notices.extend(member.name.encode() + b"\n" + content.split(b"#include", 1)[0] + b"\n")
                (LICENSES / "libressl-nc.txt").write_bytes(notices)
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(build, TARGETS))
    check_network(OUT / "jniLibs/x86_64/libneko_busybox.so")
    subprocess.run(["python3", TLS_TEST, OUT / "jniLibs/x86_64/libneko_busybox.so"], check=True)
    with tarfile.open(SOURCE, "w:gz", compresslevel=1) as bundle:
        for source in INPUTS:
            bundle.add(source, str(source.relative_to(ROOT)))
        for name in SOURCES:
            bundle.add(CACHE / name, "build/terminal-tools/downloads/" + name)
        for abi in TARGETS:
            for member, local in CONFIGS.items():
                bundle.add(OUT / abi / local, abi + "/" + member)
    stamp.write_text(key)


if __name__ == "__main__":
    main()
