from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any


@dataclass
class EvidenceAnchor:
    doc_id: str
    section: str
    snippet: str
    location: str


@dataclass
class EvalCase:
    case_id: str
    dataset_version: str
    question: str
    category: str
    difficulty: str
    reference_answer: str
    reference_document_ids: list[str]
    reference_evidence: list[EvidenceAnchor]
    expected_behavior: str
    expected_tools: list[str]
    expected_termination: str
    user_context: dict[str, Any] = field(default_factory=dict)
    split: str = "dev_debug"
    domain_scenario: str = ""
    semantic_family: str = ""
    rule_group: str = ""
    style_tags: list[str] = field(default_factory=list)
    unseen_doc_generalization: bool = False
    synthetic: bool = True
    needs_human_review: bool = False

    @classmethod
    def from_dict(cls, raw: dict[str, Any]) -> EvalCase:
        anchors = [
            EvidenceAnchor(
                doc_id=e.get("doc_id", ""),
                section=e.get("section", ""),
                snippet=e.get("snippet", ""),
                location=e.get("location", ""),
            )
            for e in raw.get("reference_evidence", [])
        ]
        return cls(
            case_id=raw["case_id"],
            dataset_version=raw["dataset_version"],
            question=raw["question"],
            category=raw["category"],
            difficulty=raw.get("difficulty", "medium"),
            reference_answer=raw.get("reference_answer", ""),
            reference_document_ids=list(raw.get("reference_document_ids", [])),
            reference_evidence=anchors,
            expected_behavior=raw.get("expected_behavior", "answer"),
            expected_tools=list(raw.get("expected_tools", ["retrieve"])),
            expected_termination=raw.get("expected_termination", "all_slots_supported"),
            user_context=dict(raw.get("user_context") or {}),
            split=raw.get("split", "dev_debug"),
            domain_scenario=raw.get("domain_scenario", ""),
            semantic_family=raw.get("semantic_family", ""),
            rule_group=raw.get("rule_group", ""),
            style_tags=list(raw.get("style_tags") or []),
            unseen_doc_generalization=bool(raw.get("unseen_doc_generalization", False)),
            synthetic=bool(raw.get("synthetic", True)),
            needs_human_review=bool(raw.get("needs_human_review", False)),
        )


@dataclass
class MetricResult:
    name: str
    score: float
    passed: bool
    threshold: float
    reason: str = ""
    framework: str = "deterministic"
    requires_llm: bool = False
    requires_embeddings: bool = False
    requires_reference: bool = False
    details: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "score": round(self.score, 6),
            "passed": self.passed,
            "threshold": self.threshold,
            "reason": self.reason,
            "framework": self.framework,
            "details": self.details,
        }
