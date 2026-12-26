#!/usr/bin/env node
// Validates progressive-disclosure anchors and issue Context Packs.
// No third-party dependencies; run with: node tooling/context-check/check.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '../..');
const errors = [];
const MAX_REFS = 10;
const MAX_REQUIRED_LINES = 400;
const REQUIRED_COVERAGE = [
  'docs/api.md',
  'docs/contracts/phase1-decisions.md',
  'docs/permissions.md',
  'docs/testing.md',
];
const CATEGORIES = ['必读', '按需', '明确不读'];

function fail(message) {
  errors.push(message);
}

function toPosix(p) {
  return p.split(path.sep).join('/');
}

function readLines(file) {
  const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
  if (lines.length > 0 && lines[lines.length - 1] === '') lines.pop();
  return lines;
}

// Parse ATX headings outside fenced code blocks.
function parseHeadings(file) {
  const lines = readLines(file);
  const headings = [];
  let fence = null;
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i];
    const fenceMatch = /^\s*(`{3,}|~{3,})/.exec(line);
    if (fenceMatch) {
      const marker = fenceMatch[1][0];
      if (!fence) fence = marker;
      else if (marker === fence) fence = null;
      continue;
    }
    if (fence) continue;
    const m = /^(#{1,6})\s+(.*?)\s*$/.exec(line);
    if (m) {
      const indexSkip = i > 0 && lines[i - 1].trim() === '<!-- index:skip -->';
      headings.push({ level: m[1].length, text: m[2].trim(), line: i + 1, index: i, indexSkip });
    }
  }
  return { lines, headings };
}

const headingCache = new Map();
function getDoc(file) {
  if (!headingCache.has(file)) headingCache.set(file, parseHeadings(file));
  return headingCache.get(file);
}

// Extract Markdown inline code spans (supports single- and multi-backtick spans).
function extractCodeSpans(text) {
  const spans = [];
  let i = 0;
  while (i < text.length) {
    if (text[i] !== '`') {
      i += 1;
      continue;
    }
    let n = 0;
    while (text[i + n] === '`') n += 1;
    let j = i + n;
    let close = -1;
    while (j < text.length) {
      if (text[j] === '`') {
        let m = 0;
        while (text[j + m] === '`') m += 1;
        if (m === n) {
          close = j;
          break;
        }
        j += m;
      } else {
        j += 1;
      }
    }
    if (close >= 0) {
      spans.push(text.slice(i + n, close));
      i = close + n;
    } else {
      i += n;
    }
  }
  return spans;
}

function extractAnchors(text) {
  const anchors = [];
  for (const span of extractCodeSpans(text)) {
    const idx = span.indexOf('#');
    if (idx <= 0) continue;
    const file = span.slice(0, idx).trim();
    if (!file.endsWith('.md')) continue;
    const heading = span.slice(idx + 1).trim();
    if (!heading) continue;
    anchors.push({ raw: span, file, heading });
  }
  return anchors;
}

function resolveAnchor(anchor, context) {
  const abs = path.resolve(root, anchor.file);
  if (!abs.startsWith(root + path.sep)) {
    fail(`${context}: 路径越界 "${anchor.raw}"`);
    return null;
  }
  if (!fs.existsSync(abs) || !fs.statSync(abs).isFile()) {
    fail(`${context}: 文件不存在 "${anchor.file}"`);
    return null;
  }
  const doc = getDoc(abs);
  const matches = doc.headings.filter((h) => h.text === anchor.heading);
  if (matches.length === 0) {
    fail(`${context}: 标题不存在 "${anchor.file}#${anchor.heading}"`);
    return null;
  }
  if (matches.length > 1) {
    fail(`${context}: 标题不唯一（${matches.length} 处）"${anchor.file}#${anchor.heading}"`);
    return null;
  }
  const h = matches[0];
  let end = doc.lines.length;
  for (const next of doc.headings) {
    if (next.line > h.line && next.level <= h.level) {
      end = next.line - 1;
      break;
    }
  }
  const sectionLines = doc.lines.slice(h.line - 1, end);
  return {
    file: anchor.file,
    heading: anchor.heading,
    level: h.level,
    startLine: h.line,
    endLine: end,
    lineCount: end - h.line + 1,
    bytes: Buffer.byteLength(sectionLines.join('\n'), 'utf8'),
  };
}

function walk(dir, predicate, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walk(full, predicate, out);
    else if (predicate(full)) out.push(full);
  }
  return out;
}

function parseStatus(text) {
  const m = /^\s*(?:\*\*)?Status:?(?:\*\*)?\s*[:：]?\s*(?:\*\*)?\s*([A-Za-z0-9_-]+)/m.exec(text);
  return m ? m[1] : null;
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
  const bodyLines = lines.slice(start + 1, end);
  const categories = { 必读: [], 按需: [], 明确不读: [] };
  let current = null;
  for (const line of bodyLines) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    const heading = /^(?:#{3,4}\s*|\*\*)?(必读|按需|明确不读)(?:\*\*)?\s*[:：]?\s*$/.exec(trimmed);
    if (heading) {
      current = heading[1];
      continue;
    }
    if (current && /^[-*]\s+/.test(trimmed)) categories[current].push(trimmed);
  }
  return { body: bodyLines.join('\n'), categories };
}

function main() {
  // 1) docs/INDEX.md anchors + coverage of all docs markdown files and their H2/H3 headings.
  const indexFile = path.join(root, 'docs/INDEX.md');
  let indexValidated = 0;
  if (!fs.existsSync(indexFile)) {
    fail('docs/INDEX.md 不存在');
  } else {
    const indexText = fs.readFileSync(indexFile, 'utf8');
    const anchors = extractAnchors(indexText);
    for (const anchor of anchors) {
      if (resolveAnchor(anchor, 'docs/INDEX.md')) indexValidated += 1;
    }
    const docsFiles = walk(path.join(root, 'docs'), (f) => f.endsWith('.md')).sort();
    for (const abs of docsFiles) {
      const rel = toPosix(path.relative(root, abs));
      if (!indexText.includes(rel)) {
        fail(`docs/INDEX.md 未列出文档 "${rel}"`);
        continue;
      }
      const doc = getDoc(abs);
      for (const h of doc.headings) {
        if (h.level < 2 || h.level > 3 || h.indexSkip) continue;
        const needle = `${rel}#${h.text}`;
        const listed = anchors.some((a) => a.file === rel && a.heading === h.text);
        if (!listed) fail(`docs/INDEX.md 缺少标题锚点 "${needle}"`);
      }
    }
  }

  // 2) AGENTS.md routing anchors (kept valid by the same checker).
  const agentsFile = path.join(root, 'AGENTS.md');
  let agentsValidated = 0;
  if (fs.existsSync(agentsFile)) {
    const text = fs.readFileSync(agentsFile, 'utf8');
    for (const anchor of extractAnchors(text)) {
      if (resolveAnchor(anchor, 'AGENTS.md')) agentsValidated += 1;
    }
  }

  // 3) Issue Context Packs.
  const issueFiles = walk(path.join(root, '.scratch'), (f) => toPosix(f).includes('/issues/') && f.endsWith('.md')).sort();
  const stats = [];
  for (const abs of issueFiles) {
    const rel = toPosix(path.relative(root, abs));
    const text = fs.readFileSync(abs, 'utf8');
    const status = parseStatus(text);
    const pack = parseContextPack(text);
    const isCurrentBatch = /^\.scratch\/equipops-core\/issues\/2[0-5]-/.test(rel);
    const required = isCurrentBatch || status === 'ready-for-agent' && !/^\.scratch\/equipops-core\/issues\/(0[1-9]|1[0-9])-/.test(rel);
    if (!pack) {
      if (required) fail(`${rel}: Status 为 ${status} 但缺少 "## Context Pack"`);
      continue;
    }
    const ctx = `${rel} Context Pack`;
    if (extractAnchors(pack.body).length === 0) {
      fail(`${ctx}: 未包含任何 path#Heading 引用`);
    }
    if (pack.body.includes('见全文')) {
      fail(`${ctx}: 禁止使用“见全文”`);
    }
    for (const category of CATEGORIES) {
      const bullets = pack.categories[category];
      if (bullets.length === 0) {
        fail(`${ctx}: 缺少或为空 "${category}" 分类`);
      }
      if (category !== '明确不读') {
        for (const bullet of bullets) {
          if (extractAnchors(bullet).length === 0) {
            fail(`${ctx}: "${category}" 条目缺少 path#Heading 引用：${bullet}`);
          }
        }
      }
    }

    const allAnchors = extractAnchors(pack.body);
    if (allAnchors.length > MAX_REFS) {
      fail(`${ctx}: 引用总数 ${allAnchors.length} 超过上限 ${MAX_REFS}`);
    }
    if (required) {
      const files = new Set(allAnchors.map((a) => a.file));
      for (const need of REQUIRED_COVERAGE) {
        if (!files.has(need)) fail(`${ctx}: 缺少对 ${need} 的引用`);
      }
    }

    const resolved = { 必读: [], 按需: [], 明确不读: [] };
    for (const category of CATEGORIES) {
      for (const bullet of pack.categories[category]) {
        for (const anchor of extractAnchors(bullet)) {
          const r = resolveAnchor(anchor, ctx);
          if (r) resolved[category].push(r);
        }
      }
    }
    const unique = (list) => {
      const map = new Map();
      for (const r of list) map.set(`${r.file}#${r.startLine}-${r.endLine}`, r);
      return [...map.values()].sort((a, b) => a.file.localeCompare(b.file) || a.startLine - b.startLine);
    };
    const reqUnique = unique(resolved.必读);
    const optUnique = unique(resolved.按需);
    const allUnique = unique([...resolved.必读, ...resolved.按需]);
    const sum = (list, key) => list.reduce((acc, r) => acc + r[key], 0);
    const requiredLines = sum(reqUnique, 'lineCount');
    if (required && requiredLines > MAX_REQUIRED_LINES) {
      fail(`${ctx}: 必读小节合计 ${requiredLines} 行，超过上限 ${MAX_REQUIRED_LINES} 行`);
    }
    const refFiles = [...new Set(allAnchors.map((a) => a.file))];
    stats.push({
      rel,
      status: status || 'unknown',
      refCount: allAnchors.length,
      required: requiredLines,
      requiredBytes: sum(reqUnique, 'bytes'),
      optional: sum(optUnique, 'lineCount'),
      optionalBytes: sum(optUnique, 'bytes'),
      totalLines: sum(allUnique, 'lineCount'),
      totalBytes: sum(allUnique, 'bytes'),
      files: refFiles,
    });
  }

  console.log(`docs/INDEX.md: ${indexValidated} 个标题锚点通过校验`);
  console.log(`AGENTS.md: ${agentsValidated} 个标题锚点通过校验`);
  for (const s of stats) {
    console.log('');
    console.log(`${s.rel} [${s.status}] 引用 ${s.refCount} 条`);
    console.log(`  引用文件: ${s.files.join(', ')}`);
    console.log(
      `  必读: ${s.required} 行 / ~${s.requiredBytes} B | 按需: ${s.optional} 行 / ~${s.optionalBytes} B | 必读+按需去重合计: ${s.totalLines} 行 / ~${s.totalBytes} B`,
    );
  }
  if (errors.length > 0) {
    console.error('');
    console.error(`FAILED (${errors.length}):`);
    for (const e of errors) console.error(`- ${e}`);
    process.exitCode = 1;
    return;
  }
  console.log('');
  console.log(`OK: ${stats.length} 个工单 Context Pack 通过校验`);
}

main();
