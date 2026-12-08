from abc import ABC, abstractmethod
from .analysis_result import ModuleResult
from .data_loader import load_snapshot


class DatasetAnalysis(ABC):
    def __init__(self, workspace, entry):
        self.workspace, self.entry = workspace, entry

    def load(self):
        return load_snapshot(self.workspace, self.entry)

    def snapshot_evidence(self):
        digest = self.entry["sha256"]
        return {"sourceDataset": self.entry["datasetReference"], "sourceSnapshotHash": digest,
                "evidenceReferences": [f"dataset://{digest}#snapshot"]}

    @abstractmethod
    def validate(self, data):
        """Raise an exception when the data cannot support this analysis."""

    @abstractmethod
    def analyze(self, data) -> ModuleResult:
        """Calculate metrics from this dataset and return the declared result."""

    def run(self):
        data = self.load()
        self.validate(data)
        return self.analyze(data)
