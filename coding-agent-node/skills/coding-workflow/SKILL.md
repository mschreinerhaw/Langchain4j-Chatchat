---
name: coding-workflow
description: Design focused regression tests and repair implementation, dependency, or execution failures using actual task evidence.
---

Start with the smallest existing test or executable reproducer. When there is no useful baseline test, derive one from the requested inputs and outputs. Check boundaries that change the contract, such as missing versus zero, Unicode equivalence, duplicate values, invalid values, and file encoding. Add representative checks to the existing runner. Use property tests when a repeatable invariant is more informative than a few examples and the project already supports them.

For case-insensitive behavior on general text, include an equivalence test beyond ASCII. Use the project's existing text comparison rules when they are defined.

After a failure, read the exception type, failing frame or assertion, and actual exit status. Match the next action to the evidence.

- Syntax, missing names, or imports: check the touched files with the project's checker or `python -m compileall`. Use Ruff or Pyright only when available and relevant.
- Missing framework API or wrong parameters: check the installed version, declaration and smallest known call before rewriting.
- Type or assertion failures: inspect the actual value and shape at the failing boundary. Exercise both the ordinary case and the boundary that failed.
- Edit conflicts: reread the latest file and replace a uniquely identified region.
- Timeout, termination or rendering failure: inspect stage, status and resource evidence. Record unresolved causes when those records are absent.

Run a failing command again after a relevant change or to collect a missing diagnostic. Retain the original error and confirm the fix with the same reproducer. Then run the affected regression tests. For requested files, confirm the actual output paths and content with a reader appropriate to the format before submitting.

Before completion, reconcile the user's requirements with the final test and execution results. Run the public entry point on a representative input and a boundary case if those checks are missing. For a generated report, check the requested title, sections, table or chart data, and whether required interactions work. A successful render or an existing file does not establish those features. Keep the checks with the existing tests and state unresolved requirements explicitly.

Resolve project files from the repository or test file location so tests can run in a clean checkout under another directory. Verify command-line input and output through the actual entry point.

Once the requested behavior and deliverables are verified, use Cline's native completion action. Refer to the passing tool receipts for the current revision. Rerun a check after a relevant change or when its earlier result is inconclusive. When resuming an interrupted task, inspect the current files and known test outcomes, then continue the unfinished work. Treat a command interrupted without an exit receipt as unknown before deciding whether it is safe to repeat.
