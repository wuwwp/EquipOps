import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '../..');
const includeArchive = !process.argv.includes('--current-only');
const targetFiles = [];

for (const name of ['README.md', 'AGENTS.md']) {
  if (!fs.existsSync(path.join(root, name))) {
    console.error(`missing required entry file: ${name} (root=${root})`);
    process.exit(1);
  }
  targetFiles.push(name);
}
if (!fs.existsSync(path.join(root, 'docs'))) {
  console.error(`missing required docs directory (root=${root})`);
  process.exit(1);
}

for (const name of ['backend/AGENTS.md', 'frontend/AGENTS.md', 'agent/AGENTS.md', 'docs/AGENTS.md']) {
  if (fs.existsSync(path.join(root, name))) targetFiles.push(name);
}

function walk(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) walk(full, out);
    else if (e.name.endsWith('.md')) out.push(path.relative(root, full).replace(/\\/g, '/'));
  }
  return out;
}

for (const f of walk(path.join(root, 'docs'))) {
  if (!includeArchive && f.startsWith('docs/archive/')) continue;
  targetFiles.push(f);
}

function stripFences(text) {
  const lines = text.split(/\r?\n/);
  let fence = null;
  const kept = [];
  for (const line of lines) {
    const m = /^\s*(`{3,}|~{3,})/.exec(line);
    if (m) {
      const c = m[1][0];
      if (!fence) {
        fence = c;
        continue;
      }
      if (c === fence) {
        fence = null;
        continue;
      }
    }
    if (!fence) kept.push(line);
  }
  return kept.join('\n');
}

const broken = [];
let checked = 0;
const linkRe = /!?\[[^\]]*\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g;

for (const rel of [...new Set(targetFiles)].sort()) {
  const abs = path.join(root, rel);
  const text = stripFences(fs.readFileSync(abs, 'utf8'));
  for (const m of text.matchAll(linkRe)) {
    let target = m[1].trim();
    if (!target || target.startsWith('#') || target.startsWith('/')) continue;
    if (/^(https?:|mailto:|tel:|data:|mem:)/i.test(target)) continue;
    target = target.replace(/^<|>$/g, '');
    const rawPath = target.split('#')[0].split('?')[0];
    if (!rawPath) continue;
    let decoded = rawPath;
    try {
      decoded = decodeURIComponent(rawPath);
    } catch {
      // 保留原值，由存在性检查报告
    }
    const resolved = path.resolve(path.dirname(abs), decoded);
    checked += 1;
    if (!fs.existsSync(resolved)) {
      broken.push({ file: rel, target, resolved: path.relative(root, resolved) });
    }
  }
}

if (checked === 0) {
  console.error(`relative links check failed: 0 links scanned across ${new Set(targetFiles).size} files (root=${root})`);
  process.exit(1);
}
if (broken.length) {
  console.error(`broken relative links: ${broken.length} (checked ${checked} links)`);
  for (const b of broken) console.error(`- ${b.file}: ${b.target} -> ${b.resolved}`);
  process.exit(1);
}
console.log(`relative links OK: ${checked} links checked across ${new Set(targetFiles).size} files`);