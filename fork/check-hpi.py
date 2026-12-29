"""Verify the HPI before generating the release checksum."""
import hashlib
import sys
import zipfile
from email.parser import BytesParser
from pathlib import Path

version, commit = sys.argv[1:]
hpi = Path("target/kubernetes.hpi")
with zipfile.ZipFile(hpi) as archive:
    raw = archive.read("META-INF/MANIFEST.MF").replace(b"\r\n", b"\n")
    manifest = BytesParser().parsebytes(raw.replace(b"\n ", b""))
    for key, expected in {"Short-Name": "kubernetes", "Plugin-Version": version}.items():
        actual = manifest.get(key)
        if actual != expected:
            raise SystemExit(f"{key}: expected {expected}, found {actual}")
    revision = manifest.get("Implementation-Build")
    if revision != commit:
        raise SystemExit(f"Wrong build revision: {revision}, expected {commit}")
    if archive.testzip() is not None:
        raise SystemExit("Corrupt HPI")
digest = hashlib.sha256(hpi.read_bytes()).hexdigest()
hpi.with_suffix(".hpi.sha256").write_text(f"{digest}  {hpi.name}\n", encoding="ascii")
print(f"Verified kubernetes {version} at {commit} (SHA-256 {digest})")
