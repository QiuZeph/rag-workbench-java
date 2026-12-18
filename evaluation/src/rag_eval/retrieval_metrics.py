from __future__ import annotations

import math
from typing import Any


def recall_at_k(retrieved: list[str], gold: list[str], k: int) -> float:
    gold_set = set(gold)
    if not gold_set or k <= 0:
        return 0.0
    hits = _unique_hits(retrieved[:k], gold_set)
    return len(hits) / len(gold_set)


def precision_at_k(retrieved: list[str], gold: list[str], k: int) -> float:
    if k <= 0:
        return 0.0
    hits = _unique_hits(retrieved[:k], set(gold))
    return len(hits) / k


def hit_rate_at_k(retrieved: list[str], gold: list[str], k: int) -> float:
    return 1.0 if recall_at_k(retrieved, gold, k) > 0 else 0.0


def mrr(retrieved: list[str], gold: list[str]) -> float:
    gold_set = set(gold)
    for rank, item in enumerate(retrieved):
        if item in gold_set:
            return 1.0 / (rank + 1)
    return 0.0


def ndcg_at_k(retrieved: list[str], gold: list[str], k: int) -> float:
    gold_set = set(gold)
    ideal_count = min(k, len(gold_set))
    if ideal_count <= 0:
        return 0.0
    ideal = sum(_discount(r) for r in range(ideal_count))
    seen: set[str] = set()
    dcg = 0.0
    for rank, item in enumerate(retrieved[:k]):
        if item in gold_set and item not in seen:
            seen.add(item)
            dcg += _discount(rank)
    return dcg / ideal if ideal > 0 else 0.0


def _unique_hits(items: list[str], gold_set: set[str]) -> set[str]:
    return {x for x in items if x in gold_set}


def _discount(rank: int) -> float:
    return math.log(2.0) / math.log(rank + 2.0)


def fuse_linear(bm25_hits: list[dict[str, Any]], vector_hits: list[dict[str, Any]], bm25_weight: float = 0.5) -> list[dict[str, Any]]:
    """Weighted min-max normalized score fusion (distinct from RRF)."""
    vec_weight = 1.0 - bm25_weight

    def _norm(hits: list[dict[str, Any]], key: str) -> dict[str, tuple[float, dict[str, Any]]]:
        raw: list[tuple[str, float, dict[str, Any]]] = []
        for h in hits:
            cid = h.get("chunkId") or h.get("docId", "")
            scores = h.get("scores") or {}
            val = scores.get(key)
            if val is None:
                val = scores.get("finalScore", 0.0)
            raw.append((cid, float(val), h))
        if not raw:
            return {}
        vals = [r[1] for r in raw]
        lo, hi = min(vals), max(vals)
        span = hi - lo if hi > lo else 1.0
        return {cid: ((v - lo) / span if hi > lo else 1.0, h) for cid, v, h in raw}

    b_map = _norm(bm25_hits, "bm25")
    v_map = _norm(vector_hits, "vector")
    all_ids = set(b_map.keys()) | set(v_map.keys())
    merged: list[tuple[float, dict[str, Any]]] = []
    for cid in all_ids:
        bs, bh = b_map.get(cid, (0.0, {}))
        vs, vh = v_map.get(cid, (0.0, {}))
        merged.append((bm25_weight * bs + vec_weight * vs, bh or vh))
    merged.sort(key=lambda pair: pair[0], reverse=True)
    return [h for _, h in merged]


def fuse_rrf(bm25_hits: list[dict[str, Any]], vector_hits: list[dict[str, Any]], rrf_k: int = 60) -> list[dict[str, Any]]:
    """Reciprocal Rank Fusion (1 / (k + rank)) fallback when cached rrfTop is absent."""
    scores: dict[str, float] = {}
    items: dict[str, dict[str, Any]] = {}
    for lst in (bm25_hits, vector_hits):
        for rank, h in enumerate(lst, start=1):
            cid = h.get("chunkId") or h.get("docId", "")
            scores[cid] = scores.get(cid, 0.0) + 1.0 / (rrf_k + rank)
            items.setdefault(cid, h)
    ordered = sorted(scores.items(), key=lambda kv: kv[1], reverse=True)
    return [items[cid] for cid, _ in ordered]


def select_scheme_hits(retrieve_debug: dict[str, Any], scheme: str, *, rrf_k: int = 60, linear_bm25_weight: float = 0.5) -> list[dict[str, Any]]:
    """Select ranked hit list for one of the 5 distinct comparison schemes."""
    bm25 = retrieve_debug.get("bm25Top") or []
    vec = retrieve_debug.get("vectorTop") or []
    if scheme == "bm25_only":
        return list(bm25)
    if scheme == "vector_only":
        return list(vec)
    if scheme == "hybrid_linear":
        return fuse_linear(bm25, vec, bm25_weight=linear_bm25_weight)
    if scheme == "hybrid_rrf":
        cached_rrf = retrieve_debug.get("rrfTop")
        return list(cached_rrf) if cached_rrf else fuse_rrf(bm25, vec, rrf_k=rrf_k)
    if scheme == "hybrid_rrf_rerank":
        return list(retrieve_debug.get("finalTop") or [])
    raise ValueError(f"Unknown retrieval scheme: {scheme}")


def score_retrieval(hits: list[dict[str, Any]], gold_doc_ids: list[str], ks: list[int] = [3, 5, 10]) -> dict[str, float]:
    """Compute document-level (chunker-invariant) retrieval metrics for a single query."""
    doc_ids = [h.get("docId", "") for h in hits if h.get("docId")]
    out: dict[str, float] = {"mrr": round(mrr(doc_ids, gold_doc_ids), 6)}
    for k in ks:
        out[f"recall@{k}"] = round(recall_at_k(doc_ids, gold_doc_ids, k), 6)
        out[f"precision@{k}"] = round(precision_at_k(doc_ids, gold_doc_ids, k), 6)
        out[f"hit_rate@{k}"] = round(hit_rate_at_k(doc_ids, gold_doc_ids, k), 6)
        out[f"ndcg@{k}"] = round(ndcg_at_k(doc_ids, gold_doc_ids, k), 6)
    return out
