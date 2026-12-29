"""Verify the HPI before generating the release checksum."""
import hashlib
import io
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
    # Release tags in the 4437 line did not always describe their uploaded assets.
    # Check the downstream features in the binary as well as the source revision.
    package = "org/csanchez/jenkins/plugins/kubernetes/"
    with zipfile.ZipFile(io.BytesIO(archive.read("WEB-INF/lib/kubernetes.jar"))) as plugin:
        for name in ("KubernetesProvisioningLimits$Reconciliation", "KubernetesProvisioningLimits$ReservationMetrics",
                     "KubernetesProvisioningLimits$PlanListener", "PodRetryListener"):
            plugin.getinfo(package + name + ".class")
        builder = plugin.read(package + "PodTemplateBuilder.class")
        for key in (b"kubernetes.jenkins.io/retry", b"kubernetes.jenkins.io/retry-attempt"):
            if len(key).to_bytes(2, "big") + key not in builder:
                raise SystemExit(f"Missing retry metadata key: {key.decode()}")
        script = plugin.read(package + "pipeline/KubernetesDeclarativeAgentScript.groovy")
        if b"K8S-DECLARATIVE:" in script:
            raise SystemExit("Experimental declarative retry logging detected")
digest = hashlib.sha256(hpi.read_bytes()).hexdigest()
hpi.with_suffix(".hpi.sha256").write_text(f"{digest}  {hpi.name}\n", encoding="ascii")
print(f"Verified kubernetes {version} at {commit} (SHA-256 {digest})")
