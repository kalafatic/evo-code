"""Metric normalization/scoring helpers."""
from __future__ import annotations

from benchmark.core.config import DOMAIN_WEIGHTS


def weighted_score(domain_scores: dict) -> float:
    total = 0.0
    for k, w in DOMAIN_WEIGHTS.items():
        total += float(domain_scores.get(k, 0.0)) * w
    return round(total, 4)


def clamp(v: float, lo: float = 0.0, hi: float = 1.0) -> float:
    return max(lo, min(hi, v))


def score_capability_matrix(matrix: dict) -> dict:
    """Computes EVO-Code average per category from measured/documented statuses."""
    scores = {}
    for capability, row in matrix.items():
        vals = []
        for system, cell in row.items():
            status = cell.get("status") if isinstance(cell, dict) else cell
            vals.append({"PASS": 1.0, "MEASURED": 1.0, "PARTIAL": 0.5,
                         "FAIL": 0.0, "UNAVAILABLE": 0.0, "NOT_TESTED": 0.0}.get(status, 0.0))
        scores[capability] = round(sum(vals) / len(vals), 3) if vals else 0
    return scores
