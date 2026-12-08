import contextlib
import gzip
import io
import json
import os
import runpy
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import github_utils
import index_pb2
from google.protobuf import json_format

SCRIPT = Path(__file__).with_name("publish-repo.py")
SHA = "1234567890abcdef1234567890abcdef12345678"
REPOSITORY = "Example/extensions-source"


class PublishRepoTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.artifacts = self.root / "artifacts"
        self.signing_key = self.root / "fingerprint.txt"
        self.signing_key.write_text("a" * 64)
        self.info_files = []
        for module, name in (
            ("en.toonkotsu", "Toonkotsu"),
            ("all.mangadotnet", "MangaDot"),
        ):
            build = self.artifacts / module / "build"
            for kind, filename in (("apk", f"{module}.apk"), ("jar", f"{module}.jar")):
                output = build / f"outputs/{kind}/release"
                output.mkdir(parents=True)
                (output / filename).write_bytes(module.encode())
            info_file = build / "keiyoushi-source-info.json"
            info_file.write_text(
                json.dumps(
                    {
                        "module": module,
                        "packageName": f"eu.kanade.tachiyomi.extension.s0mething.{module.split('.')[-1]}",
                        "name": name,
                        "versionCode": 1,
                        "versionName": "1.0.1",
                        "extensionLib": "1.6",
                        "contentWarning": 3,
                        "contentHash": module,
                        "sources": [
                            {
                                "id": "5900936305360403385",
                                "name": name,
                                "lang": "en",
                                "baseUrl": "https://example.com",
                            }
                        ],
                    }
                )
            )
            self.info_files.append(info_file)

    def publish(self):
        previous_cwd = Path.cwd()
        os.chdir(self.repo)
        try:
            with (
                patch.dict(
                    os.environ,
                    {
                        "ARTIFACTS_DIR": str(self.artifacts),
                        "REPOSITORY_SIGNING_KEY_FILE": str(self.signing_key),
                    },
                ),
                patch.object(github_utils, "REPO_NAME", REPOSITORY),
                patch.object(github_utils, "run_gh", return_value="") as gh,
                patch("sys.argv", [str(SCRIPT), "[]", SHA, "true"]),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                gh.side_effect = lambda *args, **kwargs: (
                    '{"assets": []}' if args[-1] == "assets" else ""
                )
                try:
                    runpy.run_path(str(SCRIPT), run_name="__main__")
                except SystemExit as exc:
                    self.assertEqual(exc.code, 0)
                return gh.call_args_list
        finally:
            os.chdir(previous_cwd)

    def test_bootstrap_generates_matching_indexes_and_fork_urls(self):
        calls = self.publish()
        index = index_pb2.Index()
        index.ParseFromString(gzip.decompress((self.repo / "index.pb").read_bytes()))
        json_index = json_format.Parse(
            (self.repo / "index.json").read_text(), index_pb2.Index()
        )
        self.assertEqual(index, json_index)
        self.assertEqual(index.signingKey, "a" * 64)
        self.assertEqual(index.name, "Example Extensions")
        self.assertEqual(len(index.extensionList.extensions), 2)
        for extension in index.extensionList.extensions:
            self.assertIn(
                f"github.com/{REPOSITORY}/releases/download/{SHA[:7]}/",
                extension.resources.apkUrl,
            )
            self.assertIn(
                f"raw.githubusercontent.com/{REPOSITORY}/{SHA}/",
                extension.resources.iconUrl,
            )
            self.assertTrue(
                extension.packageName.startswith(
                    "eu.kanade.tachiyomi.extension.s0mething."
                )
            )
        create = next(
            call.args for call in calls if call.args[:2] == ("release", "create")
        )
        self.assertEqual(create[create.index("--target") + 1], SHA)
        self.assertTrue((self.repo / ".nojekyll").exists())
        website = (self.repo / "index.html").read_text()
        self.assertIn("Toonkotsu", website)
        self.assertIn("MangaDot", website)
        self.assertIn(f"{REPOSITORY}/repo/index.pb", website)
        self.assertNotIn("keiyoushi/extensions", website)

    def test_unchanged_rebuild_keeps_urls_without_release_upload(self):
        self.publish()
        old_index = (self.repo / "index.pb").read_bytes()
        calls = self.publish()
        self.assertEqual(calls, [])
        self.assertEqual((self.repo / "index.pb").read_bytes(), old_index)

    def test_content_change_publishes_only_changed_extension(self):
        self.publish()
        info_file = self.info_files[0]
        info = json.loads(info_file.read_text())
        info["contentHash"] = "changed"
        info_file.write_text(json.dumps(info))
        calls = self.publish()
        upload = next(
            call.args for call in calls if call.args[:2] == ("release", "upload")
        )
        self.assertEqual(
            len([arg for arg in upload if arg.endswith((".apk", ".jar"))]), 2
        )

    def test_full_rebuild_removes_old_package_entries(self):
        self.publish()
        index_file = self.repo / "index.json"
        index = json.loads(index_file.read_text())
        old = dict(index["extensionList"]["extensions"][0])
        old["packageName"] = "eu.kanade.tachiyomi.extension.en.oldpackage"
        index["extensionList"]["extensions"].append(old)
        index_file.write_text(json.dumps(index))
        self.publish()
        extensions = json.loads(index_file.read_text())["extensionList"]["extensions"]
        self.assertEqual(len(extensions), 2)

    def test_rejects_missing_extension_output(self):
        self.info_files[0].unlink()
        with self.assertRaisesRegex(ValueError, "exactly the two"):
            self.publish()

    def test_rejects_signing_key_change(self):
        self.publish()
        self.signing_key.write_text("b" * 64)
        with self.assertRaisesRegex(ValueError, "signing certificate differs"):
            self.publish()


if __name__ == "__main__":
    unittest.main()
