---
name: framework-discovery
description: Verify an installed framework version and inspect its local API when adding framework code or repairing API and rendering failures.
---

Read the project's dependency file, existing implementation and tests before choosing a framework API. Use the installed version and source when documentation examples differ from the environment.

Resolve the helper next to the `SKILL.md` returned by the Skill listing. Run it from the project directory so project dependencies are read from the correct files.

```sh
python -I scripts/framework_probe.py env --project-dependencies --package PACKAGE --tool quarto
python -I scripts/framework_probe.py env --sandbox
python -I scripts/framework_probe.py api DISTRIBUTION module.name Class.method
python -I scripts/framework_probe.py batch DISTRIBUTION module.one:Class.method module.two:function
```

The API query reads installed package declarations and docstrings without importing the package. A static miss can represent a dynamic export, an inherited method, an editable installation or a binary extension. Use the source file named in the result, an existing project call site, or a small Sandbox check against a trusted dependency to confirm a callable's behavior. Use `inspect.signature` only after identifying the dependency and deciding that importing it in the task Sandbox is appropriate.

`--project-dependencies` lists declarations from the current directory's Python, Node.js or Maven manifest. Check the lockfile or the installed package version when constraints, profiles, or version properties leave the effective version open.

Batch related API lookups before changing code when the imports, constructor and invocation must work together. Each result has its own status. A batch with at least one resolved declaration succeeds, so retain usable results and investigate only the unresolved APIs.

Use `env --sandbox` when selecting a toolchain or investigating a resource failure. It measures the current workspace and temporary write access and reports available cgroup limits. OOM counters are cumulative for the sandbox. Use a counter change correlated with the command, or a matching host event, before attributing a failure to OOM. Read network authorization from the task grant.

For a framework that builds an execution graph, check both the computation and the graph's public interface. Run the real entry point and inspect the framework's reported inputs and outputs after adding dependencies. A previously visible output can become an intermediate when another step consumes it.

Locate the installed implementation before rewriting code after `ImportError`, `AttributeError` or an unexpected keyword argument. For a renderer, check its actual version, output engine, error location, writable HOME and temporary directory. Consult matching local examples first. Use external documentation only through an existing authorized tool and keep requests limited to public API questions and versions.

For a failed HTML or PDF render, use [the renderer checks](references/rendering.md).
