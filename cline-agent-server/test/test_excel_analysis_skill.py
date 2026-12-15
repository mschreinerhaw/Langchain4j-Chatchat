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
