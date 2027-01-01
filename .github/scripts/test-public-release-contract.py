#!/usr/bin/env python3
"""Guard the public release contract without Android builds or credentials."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
VERIFIED_EXP = "0.1.0-exp-11a68d0c2f74"
VERIFIED_SHA = "163ef0ec28efa79f458cea2901d2da613fb25ce2d61aad7d2fc956963621f698"
CORE_PIN = "0.1.0-exp-0da0bf8b156e"
CORE_SHA = "274d5549e4918b3be87618b368bcd51a68c9b189e5e4a87ead7b5eaf1c52bcb7"

def allowed_updater(version, minimum):
    return version == VERIFIED_EXP or (
        re.fullmatch(r"\d+(?:\.\d+){2,}", version) is not None and
        tuple(map(int, version.split("."))) >= minimum
    )

def declared_updater_pins(build):
    return re.findall(r'implementation\("dev\.n2k02:updater:([^"]+)"\)', build)

class PublicReleaseContract(unittest.TestCase):
    def test_only_verified_experiment_can_bypass_numeric_floor(self):
        self.assertTrue(allowed_updater(VERIFIED_EXP, (0, 1, 54)))
        self.assertTrue(allowed_updater("0.1.54", (0, 1, 54)))
        self.assertTrue(allowed_updater("0.2.0", (0, 1, 54)))
        for bad in ("0.1.53", "0.1.0", "0.1.0-exp-15094e780544",
                    "0.1.0-exp-a75ac468a5bf", "0.1.0-exp-11a68d0c2f74-SNAPSHOT", "0.1.+", "latest.release", ""):
            self.assertFalse(allowed_updater(bad, (0, 1, 54)), bad)

    def test_token_free_source(self):
        for p in (ROOT / '.github/workflows').glob('*.yml'):
            source = p.read_text()
            self.assertNotIn('secrets.ANDROID_DISTRIBUTION_TOKEN', source, str(p))
            self.assertNotIn('publish-distribution.sh', source, str(p))
        self.assertFalse((ROOT / '.github/scripts/publish-distribution.sh').exists())

    def test_runtime_uses_public_release_adapter(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        versions = declared_updater_pins(build)
        self.assertEqual(len(versions), 1)
        self.assertTrue(all(allowed_updater(v, (0, 1, 34)) for v in versions))
        if VERIFIED_EXP in versions:
            self.assertIn(VERIFIED_SHA, build)
            self.assertIn("strictly(\"0.1.0-exp-11a68d0c2f74\")", build)
            self.assertIn("strictly(\"0.1.0-exp-bbf520932885\")", build)
            self.assertIn("dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812", build)
            self.assertIn("dependsOn(verifyDashboardThemeArtifact)", build)
            self.assertIn(CORE_PIN, build)
            self.assertIn(CORE_SHA, build)
            self.assertIn('dependsOn(verifyUpdaterArtifact, verifyNetworkCoreArtifact)', build)
            self.assertIn('requested.version == networkCoreVersion', build)
            self.assertIn('if (name.endsWith("RuntimeClasspath"))', build)
        for p in (ROOT / 'app/src').rglob('*.kt'):
            if '/test/' not in str(p):
                self.assertNotIn('publishedSource = PublishedUpdateSource(', p.read_text(), str(p))

    def test_bot_pr_uses_non_publishing_validation(self):
        workflows = ROOT / '.github/workflows'
        build = (workflows / 'build.yml').read_text()
        verify = (workflows / 'experimental-apk.yml').read_text()
        release_gate = re.search(r"(?m)^  build:\n(?:    [^\n]+\n)*?    if: ([^\n]+)", build).group(1)
        self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", release_gate)
        self.assertIn("github.actor != 'dependabot[bot]'", release_gate)
        self.assertIn("!startsWith(github.event.pull_request.head.ref, 'dependabot/')", release_gate)
        self.assertRegex(verify, r"(?m)^  pull_request:$")
        self.assertRegex(verify, r"(?m)^  contents: read$")
        self.assertRegex(verify, r"(?m)^  packages: read$")
        self.assertNotIn("contents: write", verify)
        self.assertNotIn("secrets.SIGNING_", verify)
        self.assertNotIn("secrets.ANDROID_SIGNING_", verify)
        self.assertNotIn("gh release", verify)
        self.assertIn("testDebugUnitTest", verify)
        self.assertIn("assembleDebug", verify)

    def test_curated_release_notes_are_plain_bounded_and_used_in_both_channels(self):
        from release_notes import validated_notes, VERIFICATION_ONLY
        actual = (ROOT / "RELEASE_NOTES.md").read_bytes()
        experimental = validated_notes(actual, "experimental")
        stable = validated_notes(actual, "stable")
        self.assertTrue(3 <= len(experimental.splitlines()) <= 8)
        self.assertTrue(3 <= len(stable.splitlines()) <= 8)
        self.assertNotEqual(experimental, stable)
        self.assertNotIn("Delete a single saved local issue", experimental)
        workflow = (ROOT / ".github/workflows/build.yml").read_text()
        self.assertIn("### What's new", workflow)
        self.assertIn("python3 .github/scripts/release_notes.py experimental", workflow)
        self.assertIn("python3 .github/scripts/release_notes.py stable", workflow)
        self.assertNotIn("git log -20", workflow)
        self.assertIn('echo "Version code: $VERSION_CODE"', workflow)
        self.assertIn('gh release create "$tag"', workflow)
        self.assertIn('--notes-file release-notes.md', workflow)
        valid = b"## Experimental\n- Added: sample one\n- Improved: sample two\n- Fixed: sample three\n"
        for bad in (
                b"", valid, valid+b"## Stable\n- Commit: internal details\n"*3,
                valid+b"## Stable\n- Added: hidden <code>\n- Fixed: another\n- Changed: a third",
                valid+b"## Stable\n- Added: https://example.invalid\n- Fixed: another\n- Changed: a third",
                valid+b"## Stable\n- Added: "+b"x"*400+b"\n- Fixed: another\n- Changed: a third",
                valid+b"## Stable\n- Added: repeated bullet\n"*3,
                valid+b"## Stable\n- Added: commit 1234567890abcdef\n- Fixed: another\n- Changed: a third",
                b"x"*4097):
            with self.assertRaises(ValueError):
                validated_notes(bad, "experimental")
        self.assertEqual(validated_notes(valid+b"## Stable\n"+VERIFICATION_ONLY.encode(), "stable"),VERIFICATION_ONLY)

    def test_both_channels_keep_real_version_metadata(self):
        workflows = [p.read_text() for p in (ROOT / '.github/workflows').glob('*.yml')]
        publishers = [t for t in workflows if '--notes-file release-notes.md' in t or 'body_path: release-notes.md' in t]
        self.assertTrue(publishers)
        for t in publishers:
            self.assertIn('Version code:', t)
            self.assertIn('--prerelease', t)
            self.assertIn('--latest=false', t)
            self.assertTrue('RELEASE_TRACK:' in t or re.search(r'(make_latest: true|--latest[)\s])', t))


    def test_experimental_publish_requires_own_repository_and_explicit_branch(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        publish = build.split('name: Publish stable or PR experimental release', 1)[1]
        condition = publish.split('if: ', 1)[1].splitlines()[0]
        self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", condition)
        self.assertIn("github.event.pull_request.head.ref == 'experimental'", condition)
        self.assertIn("startsWith(github.event.pull_request.head.ref, 'experimental-')", condition)
        self.assertIn("github.event_name == 'push'", condition)
        self.assertNotIn('dependabot', condition)

    def test_emulator_is_manual_and_cannot_publish(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        self.assertRegex(build, r"(?m)^  workflow_dispatch:$")
        for name in ("Enable emulator virtualization", "Smoke-test signed minified APK on Android (cold-launch x3)"):
            step = build.split("- name: " + name, 1)[1].split("\n      - name:", 1)[0]
            self.assertIn("if: github.event_name == 'workflow_dispatch'", step)
        publish = build.split("name: Publish stable or PR experimental release", 1)[1]
        self.assertNotIn("workflow_dispatch", publish.split("if: ", 1)[1].splitlines()[0])
        for check in ("testDebugUnitTest", "lintDebug", "assembleRelease", "apksigner", "verify-rust-apk.py", "verify-adb-native-apk.py"):
            self.assertIn(check, build)

    def test_shizuku_only_direct_release_channels(self):
        workflows = ROOT / '.github/workflows'
        build = (workflows / 'build.yml').read_text()
        verify = (workflows / 'experimental-apk.yml').read_text()
        updater = (ROOT / 'app/src/main/java/dev/n2k02/mcplogger/LiveUpdater.kt').read_text()
        naming = (ROOT / '.github/scripts/experimental_naming.py').read_text()
        self.assertIn('branches: [main]', build)
        self.assertIn('branches: [main]', verify)
        self.assertIn('RELEASE_TRACK: shizuku', build)
        self.assertIn('tag="shizuku-v$VERSION"', build)
        self.assertIn('tag="experimental-shizuku-pr-$PR_NUMBER-run-$GITHUB_RUN_NUMBER"', build)
        self.assertIn('extra=(--latest)', build)
        self.assertIn('extra=(--prerelease --latest=false)', build)
        self.assertIn('releaseTrack = "shizuku"', updater)
        self.assertIn('shizuku-v', naming)
        self.assertFalse((workflows / 'apk-retention.yml').exists())
        self.assertFalse((ROOT / '.github/scripts/group-shizuku-downloads.py').exists())
        for file in workflows.glob('*.yml'):
            source = file.read_text()
            self.assertNotIn('group-downloads.yml', source, str(file))
            self.assertNotIn('index-downloads.yml', source, str(file))
            self.assertNotIn('downloads-stable', source, str(file))
            self.assertNotIn('downloads-experimental', source, str(file))

if __name__ == '__main__':
    unittest.main()
