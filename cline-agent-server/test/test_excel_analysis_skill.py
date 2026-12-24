import hashlib
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

from openpyxl import Workbook


ROOT = Path(__file__).resolve().parents[2]
HELPER = ROOT / "coding-agent-node/skills/excel-analysis/scripts/profile_excel.py"
FIXTURES = ROOT / "chatchat-api/src/main/resources/python-examples/data"


class ExcelAnalysisTest(unittest.TestCase):
    def profile(self, path, *args, returncode=0):
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        command = [sys.executable, "-B", str(HELPER), "--file", str(path), "--expect-sha256", digest]
        process = subprocess.run(command + list(args), capture_output=True, encoding="utf-8")
        self.assertEqual(process.returncode, returncode, process.stdout + process.stderr)
        return json.loads(process.stdout)

    def test_repository_workbooks_have_matching_verified_sales_totals(self):
        for extension in ("xls", "xlsx"):
            with self.subTest(extension=extension):
                source = FIXTURES / f"sample_sales.{extension}"
                inventory = self.profile(source, "--list-sheets")
                self.assertEqual(inventory["sheets"], ["sales"])
                self.assertTrue(inventory["headerSamples"][0]["cells"])
                profile = self.profile(source, "--sheet", "sales")
                self.assertEqual(profile["status"], "SUCCESS")
                self.assertEqual(profile["nonEmptyRows"], 4)
                self.assertEqual(profile["columns"][2]["numeric"]["sum"], "4900.65")
                batch = self.profile(source, "--all-sheets")
                self.assertEqual(batch["status"], "SUCCESS")
                self.assertEqual(batch["profiles"][0]["columns"], profile["columns"])
                self.assertEqual(hashlib.sha256(source.read_bytes()).hexdigest(), profile["sourceSha256"])

    def test_exact_key_coverage_excludes_missing_and_unsafe_columns(self):
        with TemporaryDirectory() as directory:
            source = Path(directory) / "keys.xlsx"
            book = Workbook()
            left = book.active
            left.title = "left"
            right = book.create_sheet("right")
            for sheet in (left, right):
                sheet.append(["key", "mixed", "formula", "dup", "dup"])
            for item in ["01", "02", "02", None]:
                left.append([item, 1, "=1", 1, 1])
            for item in ["02", "03"]:
                right.append([item, "1", "=1", 1, 1])
            book.save(source)
            result = self.profile(source, "--all-sheets")
            self.assertEqual(result["keyCoverage"], [{
                "column": "key", "matchedLeftToRight": "many-to-one",
                "join": {"cardinality": "N:1", "expectedJoinRows": 2, "coverage": [0.666667, 0.5],
                         "uniqueNonblank": [False, True], "matchesZeroOneMany": [[1, 2, 0], [1, 0, 1]],
                         "expansion": [0.666667, 1], "risk": "FANOUT", "semanticConfirmed": False},
                "left": {"sheet": "left", "distinct": 2, "nonBlankRows": 3, "maxPerKey": 2, "matchedRowsPerKey": [2, 2], "unmatchedRows": 1},
                "right": {"sheet": "right", "distinct": 2, "nonBlankRows": 2, "maxPerKey": 1, "matchedRowsPerKey": [1, 1], "unmatchedRows": 1}}])
            self.assertNotIn("keyCoverage", self.profile(source, "--all-sheets", "--max-rows", "2"))

    def test_quick_coverage_never_claims_a_partial_sheet(self):
        from importlib.util import module_from_spec, spec_from_file_location
        from types import SimpleNamespace
        from unittest.mock import Mock

        spec = spec_from_file_location("excel_reader", HELPER)
        reader = module_from_spec(spec)
        spec.loader.exec_module(reader)
        args = SimpleNamespace(list_sheets=True, header_row=1, inspect_keys=True, file=Mock())
        args.file.stat.return_value.st_size = 1024

        def run(size):
            def rows(book, name, start):
                yield [("text", "id")]
                for i in range(size if name == "a" else 1):
                    yield [("number", i)]
            return reader.workbook_profile(None, ["a", "b"], args, rows, "excluded")

        self.assertEqual(run(512)["keyCoverage"][0]["left"]["unmatchedRows"], 511)
        self.assertEqual(run(2)["keyCoverage"][0]["matchedLeftToRight"], "one-to-one")
        self.assertNotIn("keyCoverage", run(513))
        args.file.stat.return_value.st_size = 128 * 1024 + 1
        self.assertNotIn("keyCoverage", run(2))

    def test_inventory_distinguishes_candidate_scope_without_disclosing_values(self):
        from importlib.util import module_from_spec, spec_from_file_location
        from types import SimpleNamespace
        from unittest.mock import Mock
        spec = spec_from_file_location("excel_reader", HELPER)
        reader = module_from_spec(spec)
        spec.loader.exec_module(reader)
        args = SimpleNamespace(list_sheets=True, header_row=1, inspect_keys=True, file=Mock())
        args.file.stat.return_value.st_size = 1024
        header = [("text","group"), ("text","amount")]
        data = [[("text","private"),("number",3)], [("text","private"),("number",7)]]
        def run(content):
            def rows(*_):
                yield from content
            return reader.workbook_profile(None, ["a"], args, rows, "excluded")["headerSamples"][0]
        preamble = [[("text","title")],[("text","note")],header]
        result = run(preamble + data)
        self.assertEqual(result["scan"], {"headerRow":3, "rows":2,
                                         "columns":{"1":["text",1],"2":["number",2]}})
        self.assertNotIn("private",json.dumps(result))
        self.assertEqual(run([header]+data)["scan"]["headerRow"],1)
        for tail in ([header], [[]], [[("formula",None)]], [[("text","total")]], data*256):
            self.assertNotIn("scan", run(preamble+data+tail))
        self.assertNotIn("1",run(preamble+data+[[("blank",None),("number",2)]])["scan"]["columns"])

    def test_batch_reports_row_and_sheet_limits(self):
        with TemporaryDirectory() as directory:
            source = Path(directory) / "batch.xlsx"
            book = Workbook()
            for i in range(16):
                book.create_sheet(str(i))
            for row in [["Amount"], [5], [10]]:
                book.active.append(row)
            book.save(source)
            inventory = self.profile(source, "--list-sheets")
            self.assertEqual(inventory["headerSamples"][0]["cells"], ["Amount"])
            self.assertEqual(inventory["unsampledSheets"], ["15"])
            result = self.profile(source, "--all-sheets", "--max-rows", "1")
            self.assertEqual(result["status"], "PARTIAL_SUCCESS")
            self.assertEqual(result["skippedSheets"], ["15"])
            self.assertTrue(result["profiles"][0]["rowLimitReached"])
            self.assertEqual(result["profiles"][0]["columns"][0]["numeric"]["sum"], "5")

    def test_profiles_formula_error_and_missing_cells_without_converting_identifiers(self):
        with TemporaryDirectory() as directory:
            source = Path(directory) / "sample.xlsx"
            workbook = Workbook()
            workbook.active.title = "Overview"
            sheet = workbook.create_sheet("明细数据")
            sheet.append(["Title"])
            sheet.append(["ID", "Amount", "Amount", "Flag"])
            sheet.append(["001", 10, "=B3*2", True])
            sheet.append(["002", None, "#DIV/0!", False])
            sheet.append([None, None, None, None])
            sheet.cell(6, 257, "Outside profile width")
            workbook.save(source)

            args = ("--sheet", sheet.title, "--header-row", "2")
            profile = self.profile(source, *args)
            self.assertEqual(profile["status"], "PARTIAL_SUCCESS")
            self.assertTrue(profile["columnLimitReached"])
            self.assertEqual(profile["scannedRows"], 4)
            self.assertEqual(profile["nonEmptyRows"], 3)
            identifier, amount, formula, flag = profile["columns"]
            self.assertEqual(identifier["types"], {"text": 2})
            self.assertEqual(amount["missing"], 2)
            self.assertEqual(amount["header"], formula["header"])
            self.assertEqual(formula["types"], {"formula": 1, "error": 1})
            self.assertIsNone(formula["numeric"])
            self.assertEqual(flag["types"], {"boolean": 2})
            bounded = self.profile(source, *args, "--max-rows", "1")
            self.assertTrue(bounded["rowLimitReached"])
            self.assertEqual(bounded["nonEmptyRows"], 1)

    def test_rejects_hash_mismatch_and_invalid_legacy_workbook(self):
        source = FIXTURES / "sample_sales.xlsx"
        rejected = self.profile(source, "--expect-sha256", "0" * 64, returncode=1)
        self.assertIn("SHA-256", rejected["error"])
        with TemporaryDirectory() as directory:
            source = Path(directory) / "invalid.xls"
            source.write_bytes(b"not a workbook")
            rejected = self.profile(source, returncode=1)
            self.assertEqual(rejected["status"], "FAILED")


if __name__ == "__main__":
    unittest.main()
