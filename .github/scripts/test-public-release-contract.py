#!/usr/bin/env python3
"""Guard the public release contract without Android builds or credentials."""
from pathlib import Path
import re
import os
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]

class PublicReleaseContract(unittest.TestCase):
    def test_token_free_source(self):
        for p in (ROOT / '.github/workflows').glob('*.yml'):
            source = p.read_text()
            self.assertNotIn('secrets.ANDROID_DISTRIBUTION_TOKEN', source, str(p))
            self.assertNotIn('publish-distribution.sh', source, str(p))
        self.assertFalse((ROOT / '.github/scripts/publish-distribution.sh').exists())

    def test_runtime_uses_public_release_adapter(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        versions = re.findall(r'implementation\("dev\.n2k02:updater:([^"]+)"\)', build)
        self.assertEqual(1, len(versions))
        self.assertIn(versions[0], ('0.1.54', '0.1.0-exp-80a6fbed752f'))
        if versions[0] == '0.1.0-exp-80a6fbed752f':
            self.assertIn('04d7b9a984d327cf83e65a51c2598720efcfa4bae8dd1a4099fff578cde06fdc', build)
            self.assertIn('dependsOn(verifyExperimentalUpdaterArtifact)', build)
            self.assertIn('jni/$abi/libn2k02_updater_metadata.so', build)
        self.assertIn('0.1.0-exp-8e62557f2b5e', build)
        self.assertIn('75527b5f2e38dcea91fc9bb488ff1ae804a4cbf4864c128f920ca1780a99060f', build)
        self.assertIn('dependsOn(verifyDashboardThemeArtifact)', build)
        self.assertIn('listOf(0, 1, 54)', build)
        guard = (ROOT / '.github/workflows/updater-version-guard.yml').read_text()
        self.assertIn('(0, 1, 54)', guard)
        self.assertIn('verifyComposeMaterial3RuntimeAbi', build)
        for p in (ROOT / 'app/src').rglob('*.kt'):
            if '/test/' not in str(p):
                self.assertNotIn('publishedSource = PublishedUpdateSource(', p.read_text(), str(p))

    def test_stable_has_one_automatic_trigger(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        events = re.search(r'(?m)^on:\n((?:[ \t].*\n)+)', build).group(1)
        self.assertEqual(
            set(re.findall(r'(?m)^  (\w+):', events)),
            {'push', 'pull_request', 'workflow_dispatch'},
        )
        self.assertRegex(events, r'(?m)^  push:\n    branches: \[\s*main\s*\]$')
        self.assertRegex(
            events, r'(?m)^    types: \[opened, synchronize, reopened\]$'
        )
        self.assertNotIn('pull_request_target', build)
        self.assertIn(
            "github.event_name != 'pull_request' || "
            "github.event.pull_request.head.repo.full_name == github.repository",
            build,
        )

    def test_visible_pr_sequence_is_used_in_signed_apk(self):
        # Actual release sequence .4 on internal run 61 had a .61-debug manifest.
        env = {**os.environ, "APP": "AIDX", "GITHUB_EVENT_NAME": "pull_request",
               "GITHUB_RUN_NUMBER": "61", "BUILD_VARIANT": "Debug", "VERSION": "1.1",
               "VERSION_SUFFIX": "-experimental.4", "EXPERIMENTAL_NUMBER": "4",
               "VERSION_CODE": "100061", "APK_NAME": "AIDX-1.1-experimental.4",
               "EXPERIMENTAL_TITLE": "AIDX 1.1-experimental.4"}
        script = ROOT / ".github/scripts/release-version-contract.sh"
        def call(*args, environment=env):
            return subprocess.run(["bash", str(script), *args], env=environment,
                                  capture_output=True, text=True)
        self.assertEqual(call("expected").stdout.strip(), "1.1-experimental.4-debug")
        good = "package: name='com.aidx.app' versionCode='100061' versionName='1.1-experimental.4-debug'"
        self.assertEqual(call("verify", good).returncode, 0)
        for wrong in (good.replace("experimental.4-debug", "experimental.61-debug"),
                      good.replace("100061", "100060"), good.replace("com.aidx.app", "com.other"),
                      good.replace("-debug", ""), "", good + "\n" + good):
            self.assertNotEqual(call("verify", wrong).returncode, 0)
        for overrides in ({"VERSION_SUFFIX": ""}, {"APK_NAME": "AIDX-1.1-experimental.61"},
                          {"EXPERIMENTAL_TITLE": "AIDX 1.1-experimental.61"},
                          {"EXPERIMENTAL_NUMBER": "61"}, {"BUILD_VARIANT": "Release"}):
            self.assertNotEqual(call("expected", environment={**env, **overrides}).returncode, 0)
        for event in ("push", "workflow_dispatch"):
            stable = {**env, "GITHUB_EVENT_NAME": event, "BUILD_VARIANT": "Release",
                      "VERSION": "1.0", "VERSION_SUFFIX": "", "VERSION_CODE": "100056",
                      "APK_NAME": "AIDX-1.0"}
            self.assertEqual(call("expected", environment=stable).stdout.strip(), "1.0")
            stable_badging = "package: name='com.aidx.app' versionCode='100056' versionName='1.0'"
            self.assertEqual(call("verify", stable_badging, environment=stable).returncode, 0)
            self.assertNotEqual(call("verify", stable_badging.replace("'1.0'", "'1.0-debug'"),
                                     environment=stable).returncode, 0)
            self.assertNotEqual(call("expected", environment={**stable, "VERSION_SUFFIX": "-experimental.4"}).returncode, 0)
        build = (ROOT / ".github/workflows/build.yml").read_text()
        signing = build.split("- name: Build APK", 1)[1].split("- name: Upload signed APK", 1)[0]
        self.assertNotIn('VERSION_SUFFIX="-experimental.$GITHUB_RUN_NUMBER"', signing)
        self.assertIn('-PappVersionSuffix="$VERSION_SUFFIX"', signing)
        self.assertIn('release-version-contract.sh expected', signing)
        self.assertIn('release-version-contract.sh verify', signing)
        self.assertIn('aapt2" dump badging "$APK_NAME.apk"', signing)
        self.assertIn('tag="experimental-pr-$PR_NUMBER-run-$GITHUB_RUN_NUMBER"', build)
        self.assertIn('VERSION_CODE=$(python3 .github/scripts/version_code.py', build)

    def test_both_channels_keep_real_version_metadata(self):
        workflows = [p.read_text() for p in (ROOT / '.github/workflows').glob('*.yml')]
        publishers = [t for t in workflows if '--notes-file release-notes.md' in t or 'body_path: release-notes.md' in t]
        self.assertTrue(publishers)
        for t in publishers:
            self.assertIn('Version code:', t)
            self.assertIn('--prerelease', t)
            self.assertIn('--latest=false', t)
            self.assertRegex(t, r'(make_latest: true|--latest[)\s])')

if __name__ == '__main__':
    unittest.main()
