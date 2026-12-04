class AnalysisError(RuntimeError):
    """A deterministic diagnostic that can be forwarded to Cline."""

    def __init__(self, code, detail):
        self.code = code
        self.detail = detail
        super().__init__(f"{code}: {detail}")
