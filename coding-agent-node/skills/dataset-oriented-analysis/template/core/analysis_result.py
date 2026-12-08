"""Module output. Metric payloads follow the Analysis SDK schema as written."""
from dataclasses import dataclass, field


@dataclass
class ModuleResult:
    source_id: str
    status: str = "SUCCEEDED"
    metrics: list[dict] = field(default_factory=list)
    findings: list[str] = field(default_factory=list)
    dimensions: dict = field(default_factory=dict)
    limitations: list[str] = field(default_factory=list)
    error: str | None = None
