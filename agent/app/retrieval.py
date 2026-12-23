from __future__ import annotations

import json
import sqlite3
from dataclasses import dataclass
from pathlib import Path

from .tokenizer import build_fts_query, normalize_text, tokenize


@dataclass(frozen=True)
class RetrievedChunk:
    chunk_id: str
    doc_id: str
    title: str
    page: int
    section: str
    text: str
    normalized_text: str
    text_hash: str
    file_hash: str
    license_status: str
    license_tag: str
    applicable_equipment_types: list[str]
    score: float
    base_rank: float
    rule_boost: float


class RetrievalError(RuntimeError):
    pass


class Retriever:
    """Read-only SQLite FTS5 retriever with mandatory equipment filtering."""

    def __init__(self, db_path: Path):
        self.db_path = db_path

    def _connect(self) -> sqlite3.Connection:
        if not self.db_path.exists():
            raise RetrievalError("index missing")
        uri = f"file:{self.db_path.as_posix()}?mode=ro"
        conn = sqlite3.connect(uri, uri=True)
        conn.row_factory = sqlite3.Row
        return conn

    def meta(self) -> dict[str, str]:
        with self._connect() as conn:
            rows = conn.execute("SELECT key, value FROM rag_index_meta").fetchall()
            return {row["key"]: row["value"] for row in rows}

    def search(
        self,
        query: str,
        equipment_type: str,
        fault_type_code: str | None,
        *,
        model_route: bool,
        limit: int = 5,
    ) -> list[RetrievedChunk]:
        """Search children, aggregate by parent, filter by equipment/license before top-K.

        The SQL query joins parent metadata and filters `applicable_equipment_types`
        with JSON1 before ranking; license route and top-K are applied before the
        caller sees results.
        """
        fts_query = build_fts_query(query, fault_type_code)
        if not fts_query:
            return []
        license_clause = (
            "p.license_status = 'confirmed' AND p.license_tag = 'external_ok'"
            if model_route
            else "p.license_status IN ('confirmed', 'local_only')"
        )
        sql = f"""
            SELECT c.parent_chunk_id,
                   bm25(rag_child_fts) AS rank
            FROM rag_child_fts
            JOIN rag_child_chunk c ON c.rowid = rag_child_fts.rowid
            JOIN rag_parent_chunk p ON p.chunk_id = c.parent_chunk_id
            WHERE rag_child_fts MATCH ?
              AND p.corpus_role = 'in_index'
              AND {license_clause}
              AND EXISTS (
                  SELECT 1 FROM json_each(p.applicable_equipment_types) j
                  WHERE j.value = ?
              )
            ORDER BY rank ASC
            LIMIT 240
        """
        try:
            with self._connect() as conn:
                child_rows = conn.execute(sql, (fts_query, equipment_type)).fetchall()
                if not child_rows:
                    return []
                rank_by_parent: dict[str, float] = {}
                parent_ids: list[str] = []
                for row in child_rows:
                    parent_id = row["parent_chunk_id"]
                    if parent_id in rank_by_parent:
                        continue
                    rank_by_parent[parent_id] = float(row["rank"])
                    parent_ids.append(parent_id)
                    if len(parent_ids) >= 120:
                        break
                placeholders = ",".join("?" for _ in parent_ids)
                parents = conn.execute(
                    f"SELECT * FROM rag_parent_chunk WHERE chunk_id IN ({placeholders})",
                    parent_ids,
                ).fetchall()
        except sqlite3.Error as exc:
            raise RetrievalError(f"sqlite retrieval failed: {exc}") from exc

        query_tokens = set(tokenize(query))
        fault_terms = set(tokenize(fault_type_code or ""))
        fault_term_map = {
            "overheat": {"超温", "高温", "过热", "排气温度高", "温度"},
            "low_pressure": {"压力低", "低压", "压力不足", "供气不足", "压力"},
            "oil_leak": {"漏油", "渗油", "润滑油", "泄漏"},
            "noise": {"异响", "噪声", "敲击", "啸叫"},
            "vibration": {"振动", "振动速度", "轴承", "外圈", "内圈", "滚动体"},
        }.get(fault_type_code or "", set())
        wanted_terms = query_tokens | fault_terms | fault_term_map

        results: list[RetrievedChunk] = []
        for row in parents:
            normalized = row["normalized_text"]
            parent_tokens = set(tokenize(normalized))
            matched = len(wanted_terms & parent_tokens)
            rule_boost = 0.0
            if matched:
                rule_boost += min(matched, 6) * 0.25
            title_tokens = set(tokenize(row["title"]))
            section_tokens = set(tokenize(row["section"]))
            if wanted_terms & (title_tokens | section_tokens):
                rule_boost += 0.6
            if fault_type_code and fault_type_code.lower() in f"{row['title']} {row['section']}".lower():
                rule_boost += 0.5
            base_rank = -rank_by_parent.get(row["chunk_id"], 0.0)
            score = base_rank + rule_boost
            results.append(
                RetrievedChunk(
                    chunk_id=row["chunk_id"],
                    doc_id=row["doc_id"],
                    title=row["title"],
                    page=int(row["page"]),
                    section=row["section"],
                    text=row["text"],
                    normalized_text=normalized,
                    text_hash=row["text_hash"],
                    file_hash=row["file_hash"],
                    license_status=row["license_status"],
                    license_tag=row["license_tag"],
                    applicable_equipment_types=json.loads(row["applicable_equipment_types"]),
                    score=score,
                    base_rank=base_rank,
                    rule_boost=rule_boost,
                )
            )
        results.sort(key=lambda item: (-item.score, item.chunk_id))
        return results[:limit]

    def resolve_stable_citations(self, gold_citations: list[dict]) -> list[str]:
        """Map eval stable locations (doc_id/page/quote) to current parent chunk IDs."""
        if not gold_citations:
            return []
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT chunk_id, doc_id, page, normalized_text FROM rag_parent_chunk WHERE corpus_role = 'in_index'"
            ).fetchall()
        matched: list[str] = []
        for gold in gold_citations:
            quote = normalize_text(gold.get("quote", ""))
            for row in rows:
                if row["doc_id"] == gold.get("doc_id") and quote and quote in row["normalized_text"]:
                    if row["chunk_id"] not in matched:
                        matched.append(row["chunk_id"])
                    break
        return matched