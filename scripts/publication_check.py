"""Read-only public source and artifact checks. Never print a matched value."""
import argparse
import io
import pathlib
import re
import subprocess
import sys
import zipfile

# Synthetic examples belong on reserved domains. Public signing fingerprints are not secrets.
CONTACT = re.compile(rb"(?i)(?:[\w.+-]+@(?:gmail|googlemail|protonmail|yahoo|outlook|icloud|hotmail)\.com\b|\b[A-Z]:\\[a-z_][\w .-]{1,45}\\[a-z0-9_]|/Users/[a-z0-9_.-]+/|-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----|(?:ghp_|github_pat_|glpat-|AIzaSy)[\w-]{18,})")
UNSAFE = re.compile(rb"(?i)(?:^|/)(?:\.env(?:\..*)?|local\.properties|google-services\.json|[^/]*\.(?:keystore|jks|p12|pfx|kdbx|ovpn|pem|sqlite-wal))$")
def check(data, name=b"", depth=0):
    if UNSAFE.search(name) or CONTACT.search(name) or CONTACT.search(data):
        raise ValueError("Personal contact, local path or sensitive material needs private review")
    if name.endswith((b".arsc", b".xml")) and CONTACT.search(data.replace(b"\0", b"")):
        raise ValueError("Review encoded resource strings")
    if name.lower().endswith((b".zip", b".apk", b".jar", b".aab", b".aar")):
        if depth >= 5:
            raise ValueError("Review nested package")
        with zipfile.ZipFile(io.BytesIO(data)) as package:
            if CONTACT.search(package.comment) or sum(i.file_size for i in package.infolist()) > 950_000_000:
                raise ValueError("Review archive")
            for info in package.infolist():
                if not info.is_dir():
                    check(package.read(info), info.filename.encode(), depth + 1)

def history(ref):
    def read(*args):
        return subprocess.check_output(["git", *args])
    if read("rev-parse", "--is-shallow-repository").strip() != b"false":
        raise ValueError("Fetch complete history first")
    objects = read("rev-list", "--objects", ref).splitlines()
    seen = set()
    with subprocess.Popen(["git", "cat-file", "--batch"], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            for entry in objects:
                oid, _, path = entry.partition(b" ")
                if oid in seen:
                    continue
                seen.add(oid)
                proc.stdin.write(oid + b"\n")
                proc.stdin.flush()
                _, kind, size = proc.stdout.readline().split()
                data = proc.stdout.read(int(size))
                if len(data) != int(size) or proc.stdout.read(1) != b"\n":
                    raise ValueError("Incomplete Git object")
                check(data, path)
        finally:
            proc.stdin.close()
    if proc.returncode or not seen:
        raise ValueError("Incomplete Git review")
    print("Checked", len(seen), "Git objects")

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--ref", default="HEAD")
    parser.add_argument("artifacts", nargs="*", type=pathlib.Path)
    args = parser.parse_args()
    try:
        history(args.ref)
        for artifact in args.artifacts:
            check(artifact.read_bytes(), artifact.name.encode())
    except Exception as exc:
        sys.exit("Privacy check blocked publication. Review locally (" + type(exc).__name__ + ").")
    print("Automated screens passed. Review images, metadata and data flows before publishing.")
