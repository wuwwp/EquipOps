#!/usr/bin/env node
// Search current docs metadata/headings from docs/index.json without loading INDEX.md into context.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { INDEX_JSON_REL } from './lib.mjs';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '../..');
const indexPath = path.join(root, INDEX_JSON_REL);

if (!fs.existsSync(indexPath)) {
  console.error(`${INDEX_JSON_REL} 不存在；先运行 node tooling/docs/build-index.mjs`);
  process.exit(1);
}

const index = JSON.parse(fs.readFileSync(indexPath, 'utf8'));
const args = process.argv.slice(2);
const includeArchive = args.includes('--archive') || args.includes('--all');
const listOnly = args.includes('--list');
const limitIdx = args.findIndex((a) => a === '--limit');
let limit = 5;
if (limitIdx >= 0) {
  const n = Number(args[limitIdx + 1]);
  if (Number.isFinite(n) && n > 0) limit = Math.floor(n);
}
const queryParts = [];
for (let i = 0; i < args.length; i += 1) {
  if (args[i] === '--archive' || args[i] === '--all' || args[i] === '--list') continue;
  if (args[i] === '--limit') {
    i += 1;
    continue;
  }
  queryParts.push(args[i]);
}

const visibleDocs = index.docs.filter(
  (doc) => doc.kind !== 'archive' && doc.kind !== 'archive-index' || includeArchive,
);

function formatSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  return `${(bytes / 1024).toFixed(1)} KB`;
}

if (listOnly) {
  const order = { playbook: 0, current: 1, guide: 2, archive: 3, 'archive-index': 4 };
  const list = [...visibleDocs].sort((a, b) => (order[a.kind] ?? 9) - (order[b.kind] ?? 9) || a.path.localeCompare(b.path));
  for (const doc of list) {
    console.log(`${doc.path} [${doc.kind}] ${formatSize(doc.bytes)} | ${doc.summary}`);
  }
  process.exit(0);
}

const rawQuery = queryParts.join(' ').trim();
if (!rawQuery) {
  console.error('用法: node tooling/docs/find.mjs <关键词...> [--archive|--all] [--limit N]');
  console.error('      node tooling/docs/find.mjs --list');
  process.exit(1);
}
const fullQuery = rawQuery.toLowerCase();
const tokens = fullQuery.split(/\s+/).filter(Boolean);
const MAX_SECTION_BYTES = 12000;
const wantsFuture = /后续|未实现|future|deferred/i.test(rawQuery);

function scoreText(haystack, token, weight) {
  if (!haystack) return 0;
  if (haystack.toLowerCase().includes(token)) return weight;
  return 0;
}

const candidates = [];
for (const doc of visibleDocs) {
  const docMetaScore =
    scoreText(doc.path, fullQuery, 8) +
    scoreText(doc.summary, fullQuery, 5) +
    scoreText(doc.tags.join(' '), fullQuery, 5) +
    tokens.reduce(
      (sum, t) =>
        sum +
        scoreText(doc.path, t, 2) +
        scoreText(doc.summary, t, 2) +
        scoreText(doc.tags.join(' '), t, 2),
      0,
    );

  const futurePenalty = !wantsFuture && (doc.tags || []).some((tag) => tag === 'future' || tag === 'deferred') ? 8 : 0;
  for (const sec of doc.sections) {
    let score = 0;
    for (const token of tokens) {
      score += scoreText(sec.heading, token, token === fullQuery || tokens.length === 1 ? 12 : 7);
    }
    if (score === 0) continue;
    const oversizePenalty = sec.bytes > MAX_SECTION_BYTES ? 6 : 0;
    const total = score + docMetaScore * 0.25 - futurePenalty - oversizePenalty;
    if (total <= 0) continue;
    candidates.push({
      kind: 'section',
      score: total,
      doc,
      sec,
      anchor: `${doc.path}#${sec.heading}`,
    });
  }

  const docScore = docMetaScore - futurePenalty;
  if (docScore > 0) {
    candidates.push({
      kind: 'doc',
      score: docScore,
      doc,
      sec: null,
      anchor: doc.path,
    });
  }
}

candidates.sort(
  (a, b) => b.score - a.score || a.doc.path.localeCompare(b.doc.path) || (a.sec?.line ?? 0) - (b.sec?.line ?? 0),
);

if (candidates.length === 0) {
  console.log(`没有匹配 "${rawQuery}"；用 node tooling/docs/find.mjs --list 查看全部现行文档。`);
  process.exit(0);
}

for (const item of candidates.slice(0, limit)) {
  const { doc } = item;
  if (item.kind === 'section') {
    console.log(`${item.anchor}`);
    console.log(
      `  小节 L${item.sec.line}-L${item.sec.endLine} (${formatSize(item.sec.bytes)}) | 文档 ${formatSize(doc.bytes)} [${doc.kind}]`,
    );
    if (item.sec.bytes > MAX_SECTION_BYTES) {
      console.log('  ⚠ 该标题整节超过 12,000 字节（含子标题）；不要整读，请搜索更具体的 H3/H4 标题');
    }
  } else {
    console.log(`${item.anchor}`);
    console.log(`  文档级匹配 ${formatSize(doc.bytes)} [${doc.kind}]${doc.sections.length ? `；含 ${doc.sections.length} 个二~四级标题` : ''}`);
  }
  console.log(`  ${doc.summary}`);
}
console.log(`\n提示：锚点用反引号写成 \`path#Heading\`，按标题匹配；不要整读大文件。`);