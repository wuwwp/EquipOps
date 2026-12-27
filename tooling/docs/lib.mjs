import fs from 'node:fs';
import path from 'node:path';

export const INDEX_MD_REL = 'docs/INDEX.md';
export const INDEX_JSON_REL = 'docs/index.json';
export const MAX_CURRENT_SECTION_BYTES = 12000;

export function toPosix(filePath) {
  return filePath.split(path.sep).join('/');
}

export function normalizeText(text) {
  return String(text).replace(/\r\n?/g, '\n');
}

export function walkMarkdown(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkMarkdown(full, out);
    else if (entry.name.endsWith('.md')) out.push(full);
  }
  return out;
}

export function getDocKind(rel) {
  if (rel === 'docs/archive/README.md') return 'archive-index';
  if (rel.startsWith('docs/archive/')) return 'archive';
  if (rel.startsWith('docs/playbooks/')) return 'playbook';
  if (rel.startsWith('docs/agents/')) return 'guide';
  return 'current';
}

function parseDocMeta(lines) {
  let start = -1;
  for (let i = 0; i < Math.min(lines.length, 40); i += 1) {
    if (/^\s*<!--\s*doc-meta\s*$/.test(lines[i])) {
      start = i;
      break;
    }
  }
  if (start < 0) return { meta: null, metaStart: -1, metaEnd: -1 };

  let end = -1;
  for (let i = start + 1; i < Math.min(lines.length, start + 40); i += 1) {
    if (/^\s*-->\s*$/.test(lines[i])) {
      end = i;
      break;
    }
  }
  if (end < 0) {
    return { meta: { summary: '', tags: [], error: 'unterminated doc-meta' }, metaStart: start, metaEnd: -1 };
  }

  const fields = {};
  for (let i = start + 1; i < end; i += 1) {
    const line = lines[i].trim();
    if (!line) continue;
    const m = /^([a-zA-Z0-9_-]+)\s*:\s*(.*)$/.exec(line);
    if (m) fields[m[1].toLowerCase()] = m[2].trim();
  }
  const tags = (fields.tags || '')
    .split(/[,，]/)
    .map((tag) => tag.trim())
    .filter(Boolean);
  return {
    meta: { summary: fields.summary || '', tags, raw: fields },
    metaStart: start,
    metaEnd: end,
  };
}

export function parseDoc(absFile, rel = null) {
  const raw = normalizeText(fs.readFileSync(absFile, 'utf8'));
  const lines = raw.split('\n');
  if (lines.length > 0 && lines.at(-1) === '') lines.pop();
  const { meta, metaStart, metaEnd } = parseDocMeta(lines);

  const headings = [];
  let fence = null;
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i];
    const fm = /^\s*(`{3,}|~{3,})/.exec(line);
    if (fm) {
      const marker = fm[1][0];
      if (!fence) fence = marker;
      else if (marker === fence) fence = null;
      continue;
    }
    if (fence) continue;
    const m = /^(#{1,6})\s+(.*?)\s*$/.exec(line);
    if (m) {
      headings.push({
        level: m[1].length,
        text: m[2].trim(),
        line: i + 1,
        index: i,
        indexSkip: i > 0 && lines[i - 1].trim() === '<!-- index:skip -->',
      });
    }
  }

  for (let k = 0; k < headings.length; k += 1) {
    const h = headings[k];
    let end = lines.length;
    let hasChildren = false;
    for (let j = k + 1; j < headings.length; j += 1) {
      if (headings[j].level <= h.level) {
        end = headings[j].line - 1;
        break;
      }
      hasChildren = true;
    }
    h.endLine = end;
    h.lineCount = end - h.line + 1;
    h.bytes = Buffer.byteLength(lines.slice(h.line - 1, end).join('\n'), 'utf8');
    h.hasChildren = hasChildren;
  }

  return {
    path: rel || toPosix(absFile),
    lines,
    lineCount: lines.length,
    bytes: Buffer.byteLength(lines.join('\n'), 'utf8'),
    meta,
    metaStart,
    metaEnd,
    headings,
  };
}

export function collectDocs(root) {
  const docsDir = path.join(root, 'docs');
  return walkMarkdown(docsDir)
    .map((abs) => {
      const rel = toPosix(path.relative(root, abs));
      if (rel === INDEX_MD_REL) return null;
      const doc = parseDoc(abs, rel);
      const kind = getDocKind(rel);
      doc.kind = kind;
      doc.summary =
        doc.meta?.summary ||
        (kind === 'archive-index'
          ? '归档规则、文件映射与现行替代文档入口'
          : kind === 'archive'
            ? '历史归档快照，仅用于追溯'
            : '');
      doc.tags = doc.meta?.tags || [];
      return doc;
    })
    .filter(Boolean)
    .sort((a, b) => a.path.localeCompare(b.path));
}

export function extractCodeSpans(text) {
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

export function extractAnchors(text) {
  const anchors = [];
  for (const span of extractCodeSpans(text)) {
    const idx = span.indexOf('#');
    if (idx <= 0) continue;
    const file = span.slice(0, idx).trim().replace(/^\.\//, '');
    if (!file.endsWith('.md')) continue;
    const heading = span.slice(idx + 1).trim();
    if (!heading) continue;
    anchors.push({ raw: span.trim(), file, heading });
  }
  return anchors;
}

export function createAnchorResolver(root) {
  const cache = new Map();
  function getDocByRel(rel) {
    if (!cache.has(rel)) {
      const abs = path.join(root, rel);
      cache.set(rel, parseDoc(abs, rel));
    }
    return cache.get(rel);
  }
  return function resolveAnchor(anchor) {
    const abs = path.resolve(root, anchor.file);
    if (!abs.startsWith(root + path.sep)) {
      return { ok: false, error: `路径越界 "${anchor.raw}"` };
    }
    if (!fs.existsSync(abs) || !fs.statSync(abs).isFile()) {
      return { ok: false, error: `文件不存在 "${anchor.file}"` };
    }
    const doc = getDocByRel(anchor.file);
    const matches = doc.headings.filter((h) => h.text === anchor.heading);
    if (matches.length === 0) {
      return { ok: false, error: `标题不存在 "${anchor.file}#${anchor.heading}"` };
    }
    if (matches.length > 1) {
      return { ok: false, error: `标题不唯一（${matches.length} 处）"${anchor.file}#${anchor.heading}"` };
    }
    const h = matches[0];
    return {
      ok: true,
      result: {
        file: anchor.file,
        heading: anchor.heading,
        level: h.level,
        startLine: h.line,
        endLine: h.endLine,
        lineCount: h.lineCount,
        bytes: h.bytes,
        indexSkip: h.indexSkip,
      },
    };
  };
}

function escapeCell(value) {
  return String(value).replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
}

function formatSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  return `${(bytes / 1024).toFixed(1)} KB`;
}

function docLink(rel) {
  return rel.replace(/^docs\//, '');
}

export function renderGenerated(root) {
  const docs = collectDocs(root);
  const json = {
    schemaVersion: 1,
    generatedBy: 'tooling/docs/build-index.mjs',
    docs: docs.map((doc) => ({
      path: doc.path,
      kind: doc.kind,
      summary: doc.summary,
      tags: doc.tags,
      lines: doc.lineCount,
      bytes: doc.bytes,
      sections: doc.headings
        .filter((h) => h.level >= 2 && h.level <= 4 && !h.indexSkip)
        .map((h) => ({
          heading: h.text,
          level: h.level,
          line: h.line,
          endLine: h.endLine,
          bytes: h.bytes,
        })),
    })),
  };

  const md = [];
  md.push('# EquipOps 文档索引（自动生成）');
  md.push('');
  md.push('> **不要整篇读本页。** 定位文档和锚点用：`node tooling/docs/find.mjs "关键词"`；列出全部现行文档用：`node tooling/docs/find.mjs --list`。');
  md.push('> 完整标题元数据在 `docs/index.json`（脚本检索用，不进入模型上下文）。本页与 `docs/index.json` 由 `node tooling/docs/build-index.mjs` 生成；`--check` 只校验不写盘。');
  md.push('');
  md.push('## 使用方式');
  md.push('');
  md.push('- 开工先读 `AGENTS.md` 的任务路由，再读对应 `docs/playbooks/*.md`。');
  md.push('- Playbook 里的 `path#Heading` 用 Grep 精确匹配标题行，再用 Read 的 `offset`/`limit` 读小节；不要整读大文件。');
  md.push('- 现行参考是当前实现口径；`docs/archive/` 只用于追溯，不作为事实来源。');
  md.push('');

  const groups = [
    { kind: 'playbook', title: '任务 Playbooks', empty: '（暂无）' },
    { kind: 'current', title: '现行参考文档', empty: '（暂无）' },
    { kind: 'guide', title: '指南与协议', empty: '（暂无）' },
  ];

  for (const group of groups) {
    md.push(`## ${group.title}`);
    md.push('');
    const list = docs.filter((d) => d.kind === group.kind);
    if (list.length === 0) {
      md.push(group.empty);
      md.push('');
      continue;
    }
    md.push('| 文档 | 摘要 | 标签 | 体量 |');
    md.push('|---|---|---|---:|');
    for (const doc of list) {
      const link = `[${path.basename(doc.path)}](${docLink(doc.path)})`;
      md.push(
        `| ${link} \`${escapeCell(doc.path)}\` | ${escapeCell(doc.summary || '（缺少 summary）')} | ${escapeCell(doc.tags.join(', ') || '—')} | ${formatSize(doc.bytes)} |`,
      );
    }
    md.push('');
  }

  const archivedCount = docs.filter((d) => d.kind === 'archive' || d.kind === 'archive-index').length;
  md.push('## 归档文档');
  md.push('');
  md.push(`- ${archivedCount} 个历史快照，仅用于追溯：见 [archive/README.md](archive/README.md)；检索加 \`--archive\` 或 \`--all\`。`);
  md.push('');

  return {
    md: md.join('\n'),
    json: `${JSON.stringify(json, null, 2)}\n`,
    docs,
  };
}