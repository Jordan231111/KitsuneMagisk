import re
import shutil
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

from tools import check_translations


class PackagedTranslationsTest(unittest.TestCase):
    def test_firmware_guidance_keeps_local_and_remote_formats_in_sync(self):
        root = Path(__file__).resolve().parents[1]
        for locale, strings in check_translations.read_catalog(root, "core", None).items():
            with self.subTest(locale=locale):
                # These file names and extensions are literal even when the
                # surrounding text or the Samsung brand name is localized.
                for name in ("patch_file_msg", "download_dialog_msg", "patch_format_outputs"):
                    text = strings[name]
                    for token in ("payload.bin", "OTA", "ZIP", "AP"):
                        self.assertIn(token, text)
                for name in ("patch_file_msg", "download_dialog_msg"):
                    self.assertIn("TAR", strings[name])
                self.assertIn("HTTPS", strings["download_dialog_msg"])
                for extension in (".img", ".tar"):
                    self.assertIn(extension, strings["patch_format_outputs"])

    def test_language_picker_matches_manager_catalogs(self):
        root = Path(__file__).resolve().parents[1]
        catalog = check_translations.read_catalog(root, "core", None)
        # Preserve the historical Hinglish (hn) and Arabic-script Kurdish (ku)
        # resources until their language and script tags have been verified.
        qualifiers = catalog.keys() - {"", "hn", "ku"}
        expected = {"en"}
        for qualifier in qualifiers:
            if qualifier.startswith("b+"):
                expected.add(qualifier[2:].replace("+", "-"))
            else:
                expected.add(qualifier.replace("-r", "-"))
        config = ET.parse(root / "app/core/src/main/res/xml/locale_config.xml")
        name = "{http://schemas.android.com/apk/res/android}name"
        self.assertCountEqual(expected, [entry.attrib[name] for entry in config.findall("locale")])

    def test_manager_and_stub_keep_android_format_arguments(self):
        root = Path(__file__).resolve().parents[1]
        # Indexed placeholders can move to suit the language, but their types
        # and argument numbers must still match what the caller passes.
        def arguments(text):
            return sorted(re.findall(r"%(?:[0-9]+\$)?[dsf]", text.replace("%%", "")))

        for module in check_translations.MODULES:
            catalog = check_translations.read_catalog(root, module, None)
            defaults = catalog.pop("")
            for locale, strings in catalog.items():
                for key, value in strings.items():
                    if defaults.get(key) is None:
                        continue
                    with self.subTest(module=module, locale=locale, name=key):
                        self.assertTrue(value.strip())
                        self.assertEqual(arguments(defaults[key]), arguments(value))


class TranslationCheckTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.tool = self.root / "tools/check_translations.py"
        self.tool.parent.mkdir()
        shutil.copyfile(check_translations.__file__, self.tool)
        self.write("core/values", """
            <string name="revised">Before</string>
            <string name="removed">Gone</string>
            <string name="stable">Keep <b>this</b> wording</string>
            <string name="untranslated">Fallback</string>
            <string name="lost">Existing translation</string>
            <string name="internal" translatable="false">Constant</string>
        """)
        self.translated = """
            <string name="revised">Avant</string>
            <string name="removed">Autrefois</string>
            <string name="stable">Stable</string>
            <string name="lost">Déjà traduit</string>
        """
        self.write("core/values-fr", self.translated)
        self.write("core/values-b+sr+Latn", '<string name="revised">Pre</string>')
        self.write("stub-res/values", '<string name="revised">Stub text</string>')
        self.write("stub-res/values-fr", '<string name="revised">Stub en français</string>')
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        subprocess.run(["git", "add", "app"], cwd=self.root, check=True)
        subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                        "-c", "commit.gpgSign=false", "commit", "-qm", "Base"], cwd=self.root, check=True)

    def write(self, target, entries, filename="strings.xml"):
        module, qualifier = target.split("/")
        path = self.root / "app" / module / "src/main/res" / qualifier / filename
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(f"<resources>{entries}</resources>", encoding="utf-8")
        return path

    def run_check(self, *args):
        return subprocess.run([sys.executable, str(self.tool), *args], cwd=self.root,
                              capture_output=True, text=True)

    def test_review_working_tree_by_key_and_module(self):
        self.write("core/values", """
            <string name="revised">After</string>
            <string name="stable">Keep this
                wording</string>
            <string name="untranslated">Fallback</string>
            <string name="new">New source</string>
            <string name="lost">Existing translation</string>
            <string name="internal" translatable="false">Another constant</string>
        """)
        # An unchanged translation can move to a new file. Another locale
        # updates that same key. Only the first one needs a wording review.
        self.write("core/values-fr", '<string name="stable">Stable</string>')
        self.write("core/values-fr", '<string name="removed">Autrefois</string>'
                   '<string name="revised">Avant</string>', "kitsune.xml")
        self.write("core/values-b+sr+Latn", '<string name="revised">Posle</string>')
        self.write("core/values-night", '<string name="no_locale">Theme only</string>')
        result = self.run_check("--base", "HEAD")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([line.split() for line in result.stdout.splitlines() if line.startswith("  ")], [
            ["missing", "lost", "[fr]"],
            ["missing", "new", "[all", "2", "locales]"],
            ["obsolete", "removed", "[fr]"],
            ["review", "revised", "[fr]"],
        ])
        result = self.run_check("--locale", "b+sr+Latn", "--all-missing")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("untranslated  [b+sr+Latn]", result.stdout)
        self.assertNotIn("review ", result.stdout)
        self.assertNotIn("internal", result.stdout)
        self.assertNotIn("stub-res", result.stdout)

    def test_removed_locale_is_visible_against_base(self):
        (self.root / "app/core/src/main/res/values-b+sr+Latn/strings.xml").unlink()
        result = self.run_check("--locale", "b+sr+Latn")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("missing  revised  [b+sr+Latn]", result.stdout)

    def test_catalog_and_input_errors_fail_with_diagnostics(self):
        self.write("core/values-fr", self.translated, "duplicate.xml")
        result = self.run_check()
        self.assertEqual(result.returncode, 2)
        self.assertIn("values-fr/", result.stderr)
        self.assertIn("duplicate string", result.stderr)
        malformed = self.write("core/values-fr", "<string>", "duplicate.xml")
        result = self.run_check()
        self.assertEqual(result.returncode, 2)
        self.assertIn("values-fr/duplicate.xml", result.stderr)
        malformed.unlink()
        self.assertEqual(self.run_check("--base", "unavailable-revision").returncode, 2)
        self.assertIn("unknown locale", self.run_check("--locale", "frx").stderr)
