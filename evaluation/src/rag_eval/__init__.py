"""Independent RAGAS + DeepEval evaluation package for rag-workbench-java."""
from __future__ import annotations

import os

# Disable third-party telemetry before any lazy import of ragas / deepeval.
os.environ.setdefault("DEEPEVAL_TELEMETRY_OPT_OUT", "YES")
os.environ.setdefault("RAGAS_DO_NOT_TRACK", "true")

__version__ = "0.1.0"
