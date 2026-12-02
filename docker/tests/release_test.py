"""Offline release regression. Requires Python 3 + PyYAML, Node 24, Bash and GNU tar/coreutils."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

import yaml


ROOT = Path(__file__).resolve().parents[2]
PIPELINE = yaml.safe_load((ROOT / ".cnb.yml").read_text(encoding="utf-8"))
BASH = (Path(shutil.which("git")).parents[1] / "bin/bash.exe"
        if os.name == "nt" else shutil.which("bash"))


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data.encode())
    path.chmod(0o755)


class ReleaseTests(unittest.TestCase):
    def test_branches(self):
        release, = PIPELINE["master"]["push"]
        self.assertEqual(PIPELINE["master"], PIPELINE["main"])
        dev, = PIPELINE["dev"]["push"]
        checkout, build = dev["stages"]
        self.assertEqual(release["stages"][:2], [checkout, build])
        self.assertIn('test "$(git rev-parse HEAD)" = "$CNB_COMMIT"', checkout["script"])
        self.assertEqual(set(build["jobs"]), {"frontend", "admin-frontend", "backend"})
        for token in ["git push", "git:release", "attachments:latest", "ssh -F", "imports:"]:
            self.assertNotIn(token, yaml.safe_dump(dev))
        publish = release["stages"][2:]
        self.assertIn("git push", publish[1]["script"])
        self.assertEqual(publish[2]["type"], "git:release")
        self.assertIn("attachments", publish[3]["image"])
        self.assertIn("ssh -F", publish[4]["script"])
        # A stale checkout exits before the offline test stage itself is invoked.
        with tempfile.TemporaryDirectory() as temp:
            mismatch = 'git() { echo wrong; }; python3() { touch reached; };\n' + checkout["script"]
            result = subprocess.run([BASH, "-c", mismatch], cwd=temp,
                                    env={**os.environ, "CNB_COMMIT": "expected"})
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((Path(temp) / "reached").exists())

    def test_build_gates(self):
        jobs = PIPELINE["master"]["push"][0]["stages"][1]["jobs"]
        for job, archive in [("backend", "backend.jar"), ("frontend", "frontend.tar"),
                             ("admin-frontend", "adnubFrontend.tar")]:
            for broken in (False, True):
                with self.subTest(job=job, broken=broken), tempfile.TemporaryDirectory() as temp:
                    root = Path(temp)
                    # Use the production job script. Only dependency installation and builds
                    # are stubs. Frontend tests execute the real Node test runner.
                    write(root / "gradlew", """set -eu
case " $* " in
  *' test '*) touch tested; test "$BROKEN" = 0 || exit 11 ;;
esac
mkdir -p build/libs && echo jar > build/libs/backend.jar
""")
                    write(root / "bin/pnpm", """#!/usr/bin/env bash
set -eu
case "$*" in
  *install*) exit 0 ;;
  'run build') mkdir -p .output/server; echo built > .output/server/index.mjs ;;
  *) exit 9 ;;
esac
""")
                    app = root / ("AdminPanelUI" if job == "admin-frontend" else "frontend")
                    write(app / "tests/gate.test.cjs", """
require('node:fs').writeFileSync('../tested', 'yes')
require('node:test')('release gate fixture', () => {
    require('node:assert/strict').equal(process.env.BROKEN, '0')
})
""")
                    env = {**os.environ, "BROKEN": str(int(broken))}
                    result = subprocess.run([BASH, "-c", 'export PATH="$PWD/bin:$PATH"\n' + jobs[job]["script"]],
                                            cwd=root, env=env, capture_output=True)
                    self.assertTrue((root / "tested").exists(), result.stdout + result.stderr)
                    self.assertEqual(result.returncode == 0, not broken, result.stdout + result.stderr)
                    self.assertEqual((root / "release-assets" / archive).exists(), not broken)

    def test_deploy(self):
        with tempfile.TemporaryDirectory() as temp:
            subprocess.run([BASH, (ROOT / "docker/tests/deploy_cases.sh").as_posix(),
                            (ROOT / "docker/deploy-release.sh").as_posix()], cwd=temp, check=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
