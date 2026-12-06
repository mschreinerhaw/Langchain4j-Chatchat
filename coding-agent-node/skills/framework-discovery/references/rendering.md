# Diagnose an installed renderer

Query the renderer and the helper versions in the current Sandbox, for example `quarto --version`, `quarto pandoc --version` and `quarto typst --version`. Check that HOME and temporary directories are writable. Use `fc-list` to verify any requested fonts.

If a renderer reports malformed metadata, locate the setting in the generated source or intermediate template and check the representation that this version consumes. For example, a template that passes a string to Typst's `rgb()` requires a valid hexadecimal string rather than a CSS color name inside that string.

For interrupted renders, preserve the exact command, exit code, stderr, and any available resource or cancellation record. Exit 137 on its own only establishes termination by SIGKILL. Keep rendering inputs narrow. When an engine struggles with embedded resources, inspect the asset sizes and embedding stages before rerunning. A self-contained HTML output can reference a figure fragment and embed its shared JavaScript once.

Verify HTML and PDF independently after rendering, and check which source and artefact files the task expects to receive.
