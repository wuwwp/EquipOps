#!/usr/bin/env node
// Progressive-disclosure contract check: metadata, generated index freshness, anchors, playbooks and byte budgets.
// No third-party dependencies; run with: node tooling/context-check/check.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  INDEX_JSON_REL,
  INDEX_MD_REL,
  MAX_CURRENT_SECTION_BYTES,
  collectDocs,
  createAnchorResolver,
  extractAnchors,
  parseDoc,
  renderGenerated,
  toPosix,
} from '../docs/lib.mjs';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '../..');
const errors = [];
const MAX_PLAYBOOK_REFS = 10;
const MAX_REQUIRED_BYTES = 12000;
const MAX_TOTAL_BYTES = 36000;
const MAX_INDEX_BYTES = 24000;
const CATEGORIES = ['必读', '按需', '明确不读'];

function fail(message) {
  errors.push(message);
}

function parseContextPack(text) {
  const lines = text.split(/\r?\n/);
  let start = -1;
  for (let i = 0; i < lines.length; i += 1) {
    if (/^##\s+Context Pack\s*$/.test(lines[i])) {
      start = i;
      break;
    }
  }
  if (start < 0) return null;
  let end = lines.length;
  for (let i = start + 1; i < lines.length; i += 1) {
    if (/^#{1,2}\s+/.test(lines[i])) {
      end = i;
      break;
    }
  }
  const categories = { 必读: [], 按需: [], 明确不读: [] };
  let current = null;
  for (const line of lines.slice(start + 1, end)) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    const heading = /^(?:#{3,4}\s*|\*\*)?(必读|按需|明确不读)(?:\*\*)?\s*[:：]?\s*$/.exec(trimmed);
    if (heading) {
      current = heading[1];
      continue;
    }
    if (current && /^[-*]\s+/.test(trimmed)) categories[current].push(trimmed);
  }
  return { body: lines.slice(start + 1, end).join('\n'), categories };
}

function walkNamedFiles(dir, name, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (['.git', 'node_modules', 'target', '.venv', 'dist', '.scratch'].includes(entry.name)) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkNamedFiles(full, name, out);
    else if (entry.name === name) out.push(full);
  }
  return out;
}

function validateAnchorsInFile(rel, resolveAnchor, counter, { requireUniqueNotSkipped = true } = {}) {
  const abs = path.join(root, rel);
  const text = fs.readFileSync(abs, 'utf8');
  const anchors = extractAnchors(text);
  for (const anchor of anchors) {
    const r = resolveAnchor(anchor);
    if (!r.ok) {
      fail(`${rel}: ${r.error}`);
      continue;
    }
    if (r.result.indexSkip && requireUniqueNotSkipped) {
      fail(`${rel}: 引用了 index:skip 历史占位锚点 "${anchor.raw}"`);
      continue;
    }
    counter.count += 1;
  }
}

function main() {
  // 1) Generated index freshness + metadata + size.
  const generated = renderGenerated(root);
  for (const doc of generated.docs) {
    if (doc.kind === 'archive' || doc.kind === 'archive-index') continue;
    if (!doc.meta) fail(`${doc.path}: 缺少 doc-meta 元数据`);
    else if (!doc.summary) fail(`${doc.path}: doc-meta 缺少 summary`);
    else if (!doc.tags.length) fail(`${doc.path}: doc-meta 缺少 tags`);
  }

  for (const [rel, expected] of [
    [INDEX_MD_REL, generated.md],
    [INDEX_JSON_REL, generated.json],
  ]) {
    const abs = path.join(root, rel);
    if (!fs.existsSync(abs)) {
      fail(`${rel} 不存在；运行 node tooling/docs/build-index.mjs`);
    } else if (fs.readFileSync(abs, 'utf8').replace(/\r\n?/g, '\n') !== expected) {
      fail(`${rel} 已过期；运行 node tooling/docs/build-index.mjs 重新生成`);
    }
  }
  if (fs.existsSync(path.join(root, INDEX_MD_REL))) {
    const size = fs.statSync(path.join(root, INDEX_MD_REL)).size;
    if (size > MAX_INDEX_BYTES) fail(`${INDEX_MD_REL} 体量 ${size} B 超过上限 ${MAX_INDEX_BYTES} B`);
  }

  // 2) No legacy index:skip placeholders in current docs.
  for (const doc of generated.docs) {
    if (doc.kind === 'archive' || doc.kind === 'archive-index') continue;
    if (doc.lines.some((line) => line.includes('<!-- index:skip -->'))) {
      fail(`${doc.path}: 仍包含 legacy "<!-- index:skip -->" 标记`);
    }
  }

  // 3) Anchor references in entry files, guides, playbooks, README and all current docs.
  const resolveAnchor = createAnchorResolver(root);
  const anchorCounter = { count: 0 };

  for (const abs of walkNamedFiles(root, 'AGENTS.md')) {
    const rel = toPosix(path.relative(root, abs));
    validateAnchorsInFile(rel, resolveAnchor, anchorCounter);
  }
  validateAnchorsInFile('README.md', resolveAnchor, anchorCounter);

  const docs = collectDocs(root);
  for (const doc of docs) {
    if (doc.kind === 'archive' || doc.kind === 'archive-index' || doc.path === INDEX_MD_REL) continue;
    validateAnchorsInFile(doc.path, resolveAnchor, anchorCounter);
  }

  // 4) Playbooks: structure, ref budget, mandatory/total byte budgets, section size guard.
  const playbooks = docs.filter((d) => d.kind === 'playbook');
  if (playbooks.length === 0) fail('docs/playbooks/ 下没有 playbook');
  const stats = [];
  for (const pb of playbooks) {
    const text = fs.readFileSync(path.join(root, pb.path), 'utf8');
    const pack = parseContextPack(text);
    if (!pack) {
      fail(`${pb.path}: 缺少 "## Context Pack"`);
      continue;
    }
    const ctx = `${pb.path} Context Pack`;
    if (pack.body.includes('见全文')) fail(`${ctx}: 禁止使用“见全文”`);
    if (!pb.headings.some((h) => h.level === 2 && /验证/.test(h.text))) {
      fail(`${pb.path}: 缺少 "## 验证" 小节`);
    }

    const refsByCategory = { 必读: [], 按需: [], 明确不读: [] };
    for (const category of CATEGORIES) {
      const bullets = pack.categories[category];
      if (bullets.length === 0) {
        fail(`${ctx}: 缺少或为空 "${category}" 分类`);
        continue;
      }
      for (const bullet of bullets) {
        const anchors = extractAnchors(bullet);
        if (category !== '明确不读' && anchors.length === 0) {
          fail(`${ctx}: "${category}" 条目缺少 path#Heading 引用：${bullet.slice(0, 100)}`);
        }
        refsByCategory[category].push(...anchors);
      }
    }

    const mainRefs = [...refsByCategory.必读, ...refsByCategory.按需];
    const uniqueRefKeys = [...new Set(mainRefs.map((a) => a.raw))];
    if (uniqueRefKeys.length > MAX_PLAYBOOK_REFS) {
      fail(`${ctx}: 必读+按需唯一引用 ${uniqueRefKeys.length} 条，超过上限 ${MAX_PLAYBOOK_REFS}`);
    }
    if (uniqueRefKeys.length === 0) fail(`${ctx}: 没有引用任何锚点`);

    const resolved = { 必读: [], 按需: [] };
    for (const category of ['必读', '按需']) {
      for (const anchor of refsByCategory[category]) {
        if (anchor.file.startsWith('docs/archive/') || anchor.file === INDEX_MD_REL) {
          fail(`${ctx}: 不允许引用归档或索引页 "${anchor.raw}"`);
          continue;
        }
        const r = resolveAnchor(anchor);
        if (!r.ok) {
          fail(`${ctx}: ${r.error}`);
          continue;
        }
        if (r.result.bytes > MAX_CURRENT_SECTION_BYTES) {
          fail(
            `${ctx}: 目标小节 ${anchor.raw} 为 ${r.result.bytes} B，超过单节上限 ${MAX_CURRENT_SECTION_BYTES} B；先拆分或改指更小标题`,
          );
        }
        resolved[category].push(r.result);
      }
    }

    const unique = (list) => {
      const map = new Map();
      for (const r of list) map.set(`${r.file}#${r.startLine}-${r.endLine}`, r);
      return [...map.values()].sort((a, b) => a.file.localeCompare(b.file) || a.startLine - b.startLine);
    };
    const req = unique(resolved.必读);
    const opt = unique(resolved.按需);
    const all = unique([...req, ...opt]);
    const sum = (list, key) => list.reduce((acc, item) => acc + item[key], 0);
    const requiredBytes = sum(req, 'bytes');
    const optionalBytes = sum(opt, 'bytes');
    const totalBytes = sum(all, 'bytes');
    if (requiredBytes > MAX_REQUIRED_BYTES) {
      fail(`${ctx}: 必读合计 ${requiredBytes} B，超过上限 ${MAX_REQUIRED_BYTES} B`);
    }
    if (totalBytes > MAX_TOTAL_BYTES) {
      fail(`${ctx}: 必读+按需合计 ${totalBytes} B，超过上限 ${MAX_TOTAL_BYTES} B`);
    }
    stats.push({
      path: pb.path,
      refCount: uniqueRefKeys.length,
      requiredBytes,
      optionalBytes,
      totalBytes,
      reqCount: req.length,
      optCount: opt.length,
    });
  }

  console.log(`index: ${generated.docs.length} docs, ${Buffer.byteLength(generated.md)} B INDEX.md, ${Buffer.byteLength(generated.json)} B index.json`);
  console.log(`anchors: ${anchorCounter.count} 个 path#Heading 引用通过校验`);
  for (const s of stats) {
    console.log(
      `playbook ${s.path}: refs=${s.refCount} 必读=${s.reqCount}节/${s.requiredBytes}B 按需=${s.optCount}节/${s.optionalBytes}B 合计=${s.totalBytes}B`,
    );
  }

  if (errors.length > 0) {
    console.error(`\nFAILED (${errors.length}):`);
    for (const err of errors) console.error(`- ${err}`);
    process.exitCode = 1;
    return;
  }
  console.log(`\nOK: ${playbooks.length} 个 playbook 与 ${generated.docs.length} 篇文档通过校验`);
}

main();