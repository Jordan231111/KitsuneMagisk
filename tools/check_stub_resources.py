#!/usr/bin/env python3
"""Check that a resource-only edit regenerates the lightweight installer's strings."""

from pathlib import Path
import hashlib
import os
import subprocess
import tempfile


APP = Path(__file__).resolve().parents[1] / "app"
TASK = ":stub:generateDebugBundledResources"
BUNDLE = APP / "stub/build/generated/debug/resources/com/topjohnwu/magisk/Bytes.java"


def generate(*options: str) -> bytes:
    wrapper = "gradlew.bat" if os.name == "nt" else "gradlew"
    subprocess.run([str(APP / wrapper), "--console=plain", *options, TASK], cwd=APP, check=True)
    return hashlib.sha256(BUNDLE.read_bytes()).digest()


def main() -> None:
    # An isolated debug overlay exercises the actual Android packaging task.
    # Keep this path fixed between the builds and change only one resource.
    with tempfile.TemporaryDirectory(prefix="kitsune-stub-") as name:
        root = Path(name)
        init = root / "fixture.gradle"
        init.write_text("""
gradle.beforeProject { project ->
    if (project.path == ':stub-res') {
        project.pluginManager.withPlugin('com.android.application') {
            project.android.sourceSets.debug.res.srcDir(project.property('stubTestResources'))
        }
    }
}
""", encoding="utf-8")
        values = root / "res/values"
        values.mkdir(parents=True)
        args = ("--init-script", str(init), f"-PstubTestResources={root / 'res'}")

        def change(label: str) -> bytes:
            (values / "probe.xml").write_text(
                f'<resources><string name="upgrade_msg">{label}</string></resources>\n',
                encoding="utf-8",
            )
            return generate(*args)

        try:
            first = change("First installer prompt")
            if first != generate(*args):
                raise RuntimeError("Unchanged resources unexpectedly regenerated the installer")
            updated = change("Updated installer prompt")
            if first == updated:
                raise RuntimeError("Installer retained a stale prompt after a resource change")
        finally:
            restored = generate()  # Remove the overlay from the generated bundle on failure too.
        if restored == updated:
            raise RuntimeError("The fixture remained in the normal installer")
    print("Verified unchanged, updated and restored debug installer resources")


if __name__ == "__main__":
    main()
