"""Build the read-only SQLite FTS5 index and allowlist from the corpus registry.

Run:
    python -m app.build_index --corpus-dir corpus --out-dir data

The builder is deterministic for a fixed corpus: index_version is derived from
document metadata, parent/child chunks and tokenizer version.  The allowlist is
published atomically (temp file + fsync + rename) and keeps the previous copy.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sqlite3
import tempfile
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from pypdf import PdfReader

from .tokenizer import TOKENIZER_VERSION, normalize_text, pre_tokenize

REQUIRED_EQUIPMENT = "air_compressor"


@dataclass
class ParsedChunk:
    chunk_id: str
    doc_id: str
    title: str
    page: int
    section: str
    text: str
    normalized_text: str
    text_hash: str


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _split_long(text: str, max_chars: int = 650) -> list[str]:
    """Split overly long sections at paragraph/sentence boundaries, never mid-sentence."""
    text = normalize_text(text)
    if len(text) <= max_chars:
        return [text]
    parts: list[str] = []
    current = ""
    for sentence in re_split_sentences(text):
        if current and len(current) + len(sentence) > max_chars:
            parts.append(current.strip())
            current = sentence
        else:
            current += sentence
    if current.strip():
        parts.append(current.strip())
    return [p for p in parts if p]


def re_split_sentences(text: str) -> list[str]:
    import re

    pieces = re.split(r"(?<=[。！？；!?;])", text)
    return [p for p in (piece.strip() for piece in pieces) if p]


def parse_markdown_doc(doc: dict[str, Any], source_path: Path, file_hash: str) -> list[ParsedChunk]:
    raw = source_path.read_text(encoding="utf-8")
    lines = raw.splitlines()
    doc_title = doc["title"]
    sections: list[tuple[str, str]] = []
    current_title: str | None = None
    current_lines: list[str] = []
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("# ") and doc_title == doc["title"]:
            doc_title = stripped[2:].strip()
            continue
        if stripped.startswith("## "):
            if current_title is not None:
                sections.append((current_title, "\n".join(current_lines)))
            current_title = stripped[3:].strip()
            current_lines = []
        elif current_title is not None:
            if stripped.startswith(">"):
                continue
            current_lines.append(line)
    if current_title is not None:
        sections.append((current_title, "\n".join(current_lines)))

    # Parent chunks target ~300–600 chars.  Individual SOP sections are kept as
    # thematic units and adjacent short sections are grouped at a heading
    # boundary; we never truncate a section in the middle.
    cleaned_sections: list[tuple[str, str]] = []
    for section, body in sections:
        cleaned = normalize_text(body)
        if cleaned:
            cleaned_sections.append((section, cleaned))
    grouped: list[tuple[str, str]] = []
    current_titles: list[str] = []
    current_text = ""
    for section, body in cleaned_sections:
        candidate = (current_text + " " + body).strip() if current_text else body
        if current_text and (len(candidate) > 600 or len(current_text) >= 300):
            grouped.append(("；".join(current_titles), current_text))
            current_titles = [section]
            current_text = body
        else:
            current_titles.append(section)
            current_text = candidate
    if current_text:
        grouped.append(("；".join(current_titles), current_text))
    # Avoid a tiny trailing parent chunk by folding it into the previous one
    # when the combined text still stays within the ~300–650 char target.
    if len(grouped) >= 2 and len(grouped[-1][1]) < 300:
        merged_title = grouped[-2][0] + "；" + grouped[-1][0]
        merged_text = (grouped[-2][1] + " " + grouped[-1][1]).strip()
        if len(merged_text) <= 650:
            grouped[-2:] = [(merged_title, merged_text)]

    chunks: list[ParsedChunk] = []
    for idx, (section, cleaned) in enumerate(grouped, start=1):
        parts = _split_long(cleaned)
        for part_idx, part in enumerate(parts, start=1):
            suffix = f"{idx:02d}" if len(parts) == 1 else f"{idx:02d}-{part_idx}"
            chunks.append(
                ParsedChunk(
                    chunk_id=f"{doc['doc_id']}#p{suffix}",
                    doc_id=doc["doc_id"],
                    title=doc_title,
                    page=idx,
                    section=section,
                    text=part,
                    normalized_text=part,
                    text_hash=sha256_text(part),
                )
            )
    return chunks


def parse_pdf_doc(doc: dict[str, Any], source_path: Path, file_hash: str) -> list[ParsedChunk]:
    reader = PdfReader(str(source_path))
    chunks: list[ParsedChunk] = []
    for page_no, page in enumerate(reader.pages, start=1):
        raw_text = page.extract_text() or ""
        normalized = normalize_text(raw_text.replace("\x7f", " "))
        if len(normalized) < 80:
            continue
        first_line = normalized.split(".")[0][:80]
        # Use the first meaningful line as the section label when present.
        lines = [x.strip() for x in raw_text.replace("\x7f", "\n").splitlines() if x.strip()]
        section = next((ln for ln in lines if len(ln) >= 4), first_line).strip()
        if len(section) > 80:
            section = section[:80]
        parts = _split_long(normalized)
        for part_idx, part in enumerate(parts, start=1):
            suffix = f"{page_no}" if len(parts) == 1 else f"{page_no}-{part_idx}"
            chunks.append(
                ParsedChunk(
                    chunk_id=f"{doc['doc_id']}#p{suffix}",
                    doc_id=doc["doc_id"],
                    title=doc["title"],
                    page=page_no,
                    section=section,
                    text=part,
                    normalized_text=part,
                    text_hash=sha256_text(part),
                )
            )
    return chunks


def split_children(text: str, target_min: int = 80, target_max: int = 200) -> list[str]:
    """Split a parent chunk into roughly 80–200 character retrieval children."""
    text = normalize_text(text)
    if len(text) <= target_max:
        return [text]
    sentences = re_split_sentences(text)
    # Very long sentence: split on commas/spaces gently.
    fine: list[str] = []
    for sentence in sentences:
        if len(sentence) <= target_max:
            fine.append(sentence)
        else:
            start = 0
            while start < len(sentence):
                fine.append(sentence[start : start + target_max])
                start += target_max
    children: list[str] = []
    current = ""
    for piece in fine:
        if current and len(current) + len(piece) > target_max:
            children.append(current.strip())
            current = piece
        else:
            current += piece
    if current.strip():
        children.append(current.strip())
    # Merge tiny trailing children into previous where possible.
    merged: list[str] = []
    for child in children:
        if merged and len(child) < target_min and len(merged[-1]) + len(child) <= target_max:
            merged[-1] += child
        else:
            merged.append(child)
    return merged


def load_manifest(corpus_dir: Path) -> dict[str, dict[str, Any]]:
    manifest_path = corpus_dir.parent.parent / "docs" / "licenses" / "manifest.jsonl"
    entries: dict[str, dict[str, Any]] = {}
    if manifest_path.exists():
        for line in manifest_path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                entry = json.loads(line)
                entries[entry["doc_id"]] = entry
    return entries


def build(corpus_dir: Path, out_dir: Path) -> dict[str, Any]:
    registry_path = corpus_dir / "corpus_registry.json"
    registry = json.loads(registry_path.read_text(encoding="utf-8"))
    manifest = load_manifest(corpus_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    docs: list[dict[str, Any]] = []
    parents: list[ParsedChunk] = []
    all_chunks_by_doc: dict[str, list[ParsedChunk]] = {}
    holdout_chunks: list[ParsedChunk] = []
    for doc in registry["documents"]:
        source_path = corpus_dir / doc["path"].removeprefix("corpus/")
        if not source_path.exists():
            raise FileNotFoundError(f"Corpus source missing: {source_path}")
        file_hash = sha256_bytes(source_path.read_bytes())
        manifest_entry = manifest.get(doc["doc_id"])
        if doc.get("license_status") == "confirmed":
            if manifest_entry is None:
                raise ValueError(f"confirmed document not registered in manifest: {doc['doc_id']}")
            if manifest_entry.get("file_hash") != file_hash:
                raise ValueError(
                    f"file_hash mismatch for {doc['doc_id']}: manifest={manifest_entry.get('file_hash')} actual={file_hash}"
                )
        if doc["source_type"] == "markdown":
            chunks = parse_markdown_doc(doc, source_path, file_hash)
        elif doc["source_type"] == "pdf":
            chunks = parse_pdf_doc(doc, source_path, file_hash)
        else:
            raise ValueError(f"unsupported source_type: {doc['source_type']}")
        doc_meta = dict(doc)
        doc_meta["file_hash"] = file_hash
        docs.append(doc_meta)
        if doc.get("corpus_role") == "in_index":
            all_chunks_by_doc[doc["doc_id"]] = chunks
            parents.extend(chunks)
        else:
            holdout_chunks.extend(chunks)

    # Build deterministic version input; no timestamps so identical corpus => identical version.
    version_payload = {
        "corpus_version": registry["corpus_version"],
        "tokenizer_version": TOKENIZER_VERSION,
        "documents": [
            {
                "doc_id": d["doc_id"],
                "title": d["title"],
                "version": d["version"],
                "file_hash": d["file_hash"],
                "license_status": d["license_status"],
                "license_tag": d["license_tag"],
                "applicable_equipment_types": d["applicable_equipment_types"],
                "corpus_role": d["corpus_role"],
            }
            for d in sorted(docs, key=lambda x: x["doc_id"])
            if d.get("corpus_role") == "in_index"
        ],
        "parents": [
            {
                "chunk_id": p.chunk_id,
                "doc_id": p.doc_id,
                "title": p.title,
                "page": p.page,
                "section": p.section,
                "text_hash": p.text_hash,
                "applicable_equipment_types": next(
                    d["applicable_equipment_types"] for d in docs if d["doc_id"] == p.doc_id
                ),
            }
            for p in sorted(parents, key=lambda x: x.chunk_id)
        ],
        "children": [],
    }

    children_rows: list[tuple[str, str, str, str, str]] = []
    child_counter: dict[str, int] = {}
    for parent in parents:
        for idx, child in enumerate(split_children(parent.normalized_text), start=1):
            base = f"{parent.chunk_id}#c{idx:02d}"
            child_counter[parent.chunk_id] = max(child_counter.get(parent.chunk_id, 0), idx)
            search_text = pre_tokenize(child)
            children_rows.append((base, parent.chunk_id, search_text, child, TOKENIZER_VERSION))
            version_payload["children"].append(
                {
                    "child_id": base,
                    "parent_chunk_id": parent.chunk_id,
                    "search_text": search_text,
                    "tokenizer_version": TOKENIZER_VERSION,
                }
            )
    version_payload["children"].sort(key=lambda x: x["child_id"])
    index_version = sha256_text(json.dumps(version_payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")))

    # Write SQLite atomically.
    db_target = out_dir / "rag.sqlite3"
    fd, tmp_name = tempfile.mkstemp(prefix="rag-", suffix=".sqlite3", dir=str(out_dir))
    os.close(fd)
    tmp_db = Path(tmp_name)
    try:
        conn = sqlite3.connect(tmp_db)
        cur = conn.cursor()
        cur.executescript(
            """
            PRAGMA journal_mode=DELETE;
            CREATE TABLE rag_index_meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            CREATE TABLE rag_document (
                doc_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                version TEXT NOT NULL,
                file_hash TEXT NOT NULL,
                source_type TEXT NOT NULL,
                license_status TEXT NOT NULL,
                license_tag TEXT NOT NULL,
                applicable_equipment_types TEXT NOT NULL,
                corpus_role TEXT NOT NULL,
                document_kind TEXT NOT NULL
            );
            CREATE TABLE rag_parent_chunk (
                chunk_id TEXT PRIMARY KEY,
                doc_id TEXT NOT NULL,
                title TEXT NOT NULL,
                page INTEGER NOT NULL,
                section TEXT NOT NULL,
                text TEXT NOT NULL,
                normalized_text TEXT NOT NULL,
                text_hash TEXT NOT NULL,
                file_hash TEXT NOT NULL,
                license_status TEXT NOT NULL,
                license_tag TEXT NOT NULL,
                applicable_equipment_types TEXT NOT NULL,
                corpus_role TEXT NOT NULL
            );
            CREATE TABLE rag_child_chunk (
                child_id TEXT PRIMARY KEY,
                parent_chunk_id TEXT NOT NULL,
                search_text TEXT NOT NULL,
                text TEXT NOT NULL,
                tokenizer_version TEXT NOT NULL
            );
            CREATE VIRTUAL TABLE rag_child_fts USING fts5(
                search_text,
                tokenize='unicode61 remove_diacritics 2'
            );
            """
        )
        meta = {
            "index_version": index_version,
            "corpus_version": registry["corpus_version"],
            "tokenizer_version": TOKENIZER_VERSION,
            "equipment_type": REQUIRED_EQUIPMENT,
            "built_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        }
        cur.executemany("INSERT INTO rag_index_meta(key,value) VALUES (?,?)", list(meta.items()))
        for d in docs:
            cur.execute(
                "INSERT INTO rag_document VALUES (?,?,?,?,?,?,?,?,?,?)",
                (
                    d["doc_id"], d["title"], d["version"], d["file_hash"], d["source_type"],
                    d["license_status"], d["license_tag"],
                    json.dumps(d["applicable_equipment_types"], ensure_ascii=False),
                    d["corpus_role"], d["document_kind"],
                ),
            )
        docs_by_id = {d["doc_id"]: d for d in docs}
        for p in parents:
            d = docs_by_id[p.doc_id]
            cur.execute(
                "INSERT INTO rag_parent_chunk VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    p.chunk_id, p.doc_id, p.title, p.page, p.section, p.text, p.normalized_text,
                    p.text_hash, d["file_hash"], d["license_status"], d["license_tag"],
                    json.dumps(d["applicable_equipment_types"], ensure_ascii=False), d["corpus_role"],
                ),
            )
        for child_id, parent_id, search_text, child_text, tok_ver in children_rows:
            cur.execute(
                "INSERT INTO rag_child_chunk(child_id,parent_chunk_id,search_text,text,tokenizer_version) VALUES (?,?,?,?,?)",
                (child_id, parent_id, search_text, child_text, tok_ver),
            )
            rowid = cur.lastrowid
            cur.execute("INSERT INTO rag_child_fts(rowid, search_text) VALUES (?,?)", (rowid, search_text))
        conn.commit()
        # Sanity: FTS5 queryable and row count matches.
        child_count = cur.execute("SELECT COUNT(*) FROM rag_child_chunk").fetchone()[0]
        fts_count = cur.execute("SELECT COUNT(*) FROM rag_child_fts").fetchone()[0]
        if child_count != fts_count:
            raise RuntimeError(f"FTS row mismatch: {child_count} != {fts_count}")
        conn.close()
        os.replace(tmp_db, db_target)
    finally:
        if tmp_db.exists():
            tmp_db.unlink()

    # Allowlist: confirmed + external_ok + air_compressor + in_index parents only.
    allowlist_entries = []
    for p in sorted(parents, key=lambda x: x.chunk_id):
        d = docs_by_id[p.doc_id]
        if not (
            d["license_status"] == "confirmed"
            and d["license_tag"] == "external_ok"
            and REQUIRED_EQUIPMENT in d["applicable_equipment_types"]
            and d["corpus_role"] == "in_index"
        ):
            continue
        allowlist_entries.append(
            {
                "chunk_id": p.chunk_id,
                "doc_id": p.doc_id,
                "title": p.title,
                "page": p.page,
                "section": p.section,
                "applicable_equipment_types": d["applicable_equipment_types"],
                "file_hash": d["file_hash"],
                "text_hash": p.text_hash,
                "normalized_text": p.normalized_text,
                "license_status": d["license_status"],
                "license_tag": d["license_tag"],
                "doc_version": d["version"],
            }
        )
    allowlist_payload = {
        "index_version": index_version,
        "corpus_version": registry["corpus_version"],
        "tokenizer_version": TOKENIZER_VERSION,
        "entries": allowlist_entries,
    }
    allowlist_target = out_dir / "allowlist.json"
    if allowlist_target.exists():
        shutil.copy2(allowlist_target, out_dir / "allowlist.prev.json")
    tmp_allow = out_dir / "allowlist.json.tmp"
    with tmp_allow.open("w", encoding="utf-8", newline="\n") as handle:
        json.dump(allowlist_payload, handle, ensure_ascii=False, indent=2, sort_keys=True)
        handle.write("\n")
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(tmp_allow, allowlist_target)

    report = {
        "index_version": index_version,
        "corpus_version": registry["corpus_version"],
        "tokenizer_version": TOKENIZER_VERSION,
        "document_count": len(docs),
        "indexed_document_count": len([d for d in docs if d["corpus_role"] == "in_index"]),
        "holdout_document_count": len([d for d in docs if d["corpus_role"] == "holdout"]),
        "parent_chunk_count": len(parents),
        "child_chunk_count": len(children_rows),
        "allowlist_entry_count": len(allowlist_entries),
        "holdout_chunk_count": len(holdout_chunks),
        "db_bytes": db_target.stat().st_size,
        "allowlist_bytes": allowlist_target.stat().st_size,
    }
    report_path = out_dir / "build_report.json"
    tmp_report = out_dir / "build_report.json.tmp"
    tmp_report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp_report, report_path)
    return report


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--corpus-dir", default=str(Path(__file__).resolve().parent.parent / "corpus"))
    parser.add_argument("--out-dir", default=str(Path(__file__).resolve().parent.parent / "data"))
    args = parser.parse_args()
    report = build(Path(args.corpus_dir).resolve(), Path(args.out_dir).resolve())
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()