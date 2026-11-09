"""Pure G12 regressions. All marker strings are inert fixtures, never executed."""

import contextlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import check_g12_markers as guard


# Exact old-pattern false-positive lines from integration f84b89d090c6ae204a5289f1231e75f4d655d05c.
EXPOSED_REGRESSIONS = (
    ("android/core/protocol/src/main/kotlin/cn/worktool/open/core/protocol/pair/RecoveryPairingClient.kt", 29,
     " * constructor/copy/from-JSON API is exposed to the app. Only a later atomic"),
    ("android/core/protocol-android/src/main/java/cn/worktool/open/core/protocol/android/RecoveryInstallation.kt", 27,
     "/** Adapter boundary, never exposed as caller-supplied paths/owner strings. */"),
    ("server/cmd/server/controlled_retention_test.go", 138,
     '\t\tt.Fatal("device route exposed", code)'),
    ("server/internal/admin/controlled_ui_test.go", 44,
     '\t\t\tt.Fatal("unsupported bootstrap/pair route exposed")'),
    ("server/internal/store/sqlite/controlled_admin_bootstrap.go", 32,
     "// beforeCommit is package-private fault injection, never exposed by the CLI."),
    ("server/internal/store/sqlite/controlled_admin_registry_test.go", 251,
     "\t// Test-only external authority change; no production credential writer is exposed."),
    ("server/internal/store/sqlite/query_retention.go", 270,
     "\t// Internal store callers may omit a session context; exposed ingress owners"),
    ("server/internal/store/sqlite/registry_profile.go", 283,
     "// register is deliberately private and not exposed by the init/check command."),
)


class MarkerTests(unittest.TestCase):
    def test_eight_original_false_positives(self):
        self.assertEqual(len(EXPOSED_REGRESSIONS), 8)
        for path, line, text in EXPOSED_REGRESSIONS:
            with self.subTest(path=path, line=line):
                self.assertIsNotNone(guard.MARKERS.search(text), "old pattern must reject")
                self.assertEqual(list(guard.marker_matches(text)), [])

    def test_complete_exposed_word_only(self):
        for text in ("exposed", "EXPOSED", "ExPoSeD", "(exposed).", "not exposed\n", "exposed; exposed"):
            with self.subTest(text=text):
                self.assertEqual(list(guard.marker_matches(text)), [])

    def test_real_markers_and_identifier_substrings_remain_forbidden(self):
        for text in (
            "frida", "FRIDA", "FridaGadget", "frida-server", "libfrida-gadget.so",
            "prefixfridasuffix", "xposed", "XPOSED", "XposedBridge", "IXposedHookLoadPackage",
            "de.robv.android.xposed.XposedBridge", "prefixXposedSuffix", "DexClassLoader",
            "dalvik.system.DexClassLoader", "prefixdexclassloadersuffix", "dExClAsSlOaDeR",
            "unexposed", "exposedBridge", "_exposed", "exposed_", "$exposed", "exposed$",
            "exposed2", "2exposed", "\u03b1exposed", "exposed\u03b1", "\u0301exposed", "exposed\u0301",
            "prefixeXposed", "eXposedSuffix", "\u203fexposed", "exposed\u203f",
            "\u200dexposed", "exposed\u200dSuffix",
        ):
            with self.subTest(text=text):
                self.assertTrue(list(guard.marker_matches(text)))

    def test_exposed_never_exempts_the_line_or_another_occurrence(self):
        for text, expected in (
            ("exposed + XposedBridge", ["Xposed"]),
            ("XposedBridge exposed", ["Xposed"]),
            ("exposed + IXposedHookLoadPackage + FridaGadget + DexClassLoader",
             ["Xposed", "Frida", "DexClassLoader"]),
            ("exposedXposedBridge", ["xposed", "Xposed"]),
            ("EXPOSED; eXposedBridge; exposed", ["Xposed"]),
        ):
            with self.subTest(text=text):
                self.assertEqual([m.group() for m in guard.marker_matches(text)], expected)


class RepositoryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for name in guard.ROOTS:
            (self.root / name).mkdir()

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def run_main(self):
        with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(io.StringIO()) as err:
            code = guard.main([], repo_root=self.root)
        return code, out.getvalue(), err.getvalue()

    def test_original_roots_and_extensions_are_exact(self):
        self.assertEqual(guard.ROOTS, ("android", "server", "admin", "protocol", "infra"))
        self.assertEqual(guard.SUFFIXES, (".kt", ".go", ".ts"))
        for root in guard.ROOTS:
            for extension in guard.SUFFIXES:
                self.write(f"{root}/nested/Source{extension}", "XposedBridge")
        count, findings = guard.scan_repository(self.root)
        self.assertEqual(count, 15)
        self.assertEqual(len(findings), 15)

    def test_real_product_paths_and_original_false_positive_lines(self):
        for path, line, text in EXPOSED_REGRESSIONS:
            self.write(path, "\n" * (line - 1) + text + "\n")
        self.assertEqual(guard.scan_repository(self.root), (8, []))
        self.assertEqual(self.run_main()[0], 0)
        path, line, text = EXPOSED_REGRESSIONS[0]
        self.write(path, "\n" * (line - 1) + text + " XposedBridge\n")
        count, findings = guard.scan_repository(self.root)
        self.assertEqual(count, 8)
        self.assertEqual(findings, [(path, line, len(text) + 2, "Xposed")])
        self.assertEqual(self.run_main()[0], 1)

    def test_source_tests_and_lab_are_not_exempt(self):
        paths = (
            "android/app/src/test/java/cn/worktool/open/app/GuardTest.kt",
            "android/app/src/labDebug/java/cn/worktool/open/app/lab/Guard.kt",
            "server/internal/admin/guard_test.go",
            "admin/src/guard.ts",
            "protocol/nested/guard.go",
            "infra/nested/guard.ts",
        )
        for path in paths:
            self.write(path, "// exposed + IXposedHookLoadPackage\n")
        count, findings = guard.scan_repository(self.root)
        self.assertEqual(count, len(paths))
        self.assertEqual({row[0] for row in findings}, set(paths))

    def test_original_non_source_extensions_and_outside_roots_stay_outside_scope(self):
        self.write("android/Clean.kt", "// exposed\n")
        for suffix in (".kts", ".java", ".js", ".json", ".md", ".KT", ".GO", ".TS"):
            self.write("android/NotScanned" + suffix, "FridaGadget")
        self.write("test/Fixture.kt", "XposedBridge")
        self.write("docs/Fixture.go", "DexClassLoader")
        self.assertEqual(guard.scan_repository(self.root), (1, []))

    def test_missing_any_required_root_is_not_green(self):
        self.write("android/Clean.kt", "// exposed")
        (self.root / "infra").rmdir()
        self.assertEqual(self.run_main()[0], 2)

    def test_all_missing_roots_and_empty_scan_are_not_green(self):
        self.assertEqual(self.run_main()[0], 2)
        for name in guard.ROOTS:
            (self.root / name).rmdir()
        self.assertEqual(self.run_main()[0], 2)

    def test_non_directory_root_is_not_green(self):
        (self.root / "infra").rmdir()
        (self.root / "infra").write_text("not a directory", encoding="utf-8")
        self.assertEqual(self.run_main()[0], 2)

    def test_invalid_utf8_is_not_green(self):
        self.write("android/Invalid.kt", "").write_bytes(b"// exposed\n\xff")
        code, out, err = self.run_main()
        self.assertEqual(code, 2)
        self.assertNotIn("G12 passed", out)
        self.assertIn("incomplete", err)

    def test_read_error_is_not_green(self):
        self.write("android/Unreadable.kt", "// exposed")
        with mock.patch.object(Path, "open", side_effect=PermissionError("fixture read denied")):
            self.assertEqual(self.run_main()[0], 2)

    def test_walk_error_is_not_green(self):
        def broken_walk(root, **kwargs):
            kwargs["onerror"](PermissionError("fixture traversal denied"))
        with mock.patch.object(guard.os, "walk", side_effect=broken_walk):
            self.assertEqual(self.run_main()[0], 2)

    def test_link_or_reparse_point_is_not_silently_skipped(self):
        # A metadata fixture avoids requiring symlink privileges on Windows.
        for info in (
            mock.Mock(st_mode=guard.stat.S_IFLNK, st_file_attributes=0),
            mock.Mock(st_mode=guard.stat.S_IFDIR, st_file_attributes=0x400),
        ):
            with self.subTest(info=info), mock.patch.object(Path, "lstat", return_value=info), \
                    mock.patch.object(guard.stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400, create=True):
                self.assertEqual(self.run_main()[0], 2)


class WorkflowTests(unittest.TestCase):
    def test_ci_runs_tests_then_checker_without_a_soft_failure(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        step = next(block for block in workflow.split("      - name:") if "G12-lite" in block)
        self.assertEqual(step.split("        run: |\n", 1)[1].strip().splitlines(), [
            "python3 -B test/test_g12_markers.py",
            "          python3 -B test/check_g12_markers.py",
        ])
        self.assertNotIn("continue-on-error", step)


if __name__ == "__main__":
    unittest.main()
