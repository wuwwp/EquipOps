import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const toolsDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(toolsDir, '../..');

function makeTempRepo() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'equipops-docs-tool-'));
  fs.mkdirSync(path.join(root, 'tooling/docs'), { recursive: true });
  fs.mkdirSync(path.join(root, 'docs'), { recursive: true });
  for (const name of ['build-index.mjs', 'check-links.mjs']) {
    fs.copyFileSync(path.join(toolsDir, name), path.join(root, 'tooling/docs', name));
  }
  return root;
}

function runNode(script, cwd) {
  return spawnSync(process.execPath, [script], { cwd, encoding: 'utf8' });
}

test('build-index: 保留含嵌套反引号标题的人工摘要、归一 CRLF 且连续生成稳定', () => {
  const root = makeTempRepo();
  try {
    fs.writeFileSync(
      path.join(root, 'docs/sample.md'),
      '# Sample\n\n## A `code` heading\n\n第一行用途。\n\n## Plain section\n\n第二行用途。\n',
    );
    const script = path.join(root, 'tooling/docs/build-index.mjs');
    let res = runNode(script, path.join(root, 'tooling'));
    assert.equal(res.status, 0, res.stderr);
    const indexFile = path.join(root, 'docs/INDEX.md');
    let text = fs.readFileSync(indexFile, 'utf8');
    assert.match(text, /``docs\/sample\.md#A `code` heading ``/);

    const lines = text.split('\n').map((line) => {
      if (!line.includes('docs/sample.md#A `code` heading')) return line;
      const cells = line.split(' | ');
      cells[3] = '人工摘要保留测试';
      return cells.join(' | ');
    });
    fs.writeFileSync(indexFile, lines.join('\r\n'));

    res = runNode(script, repoRoot);
    assert.equal(res.status, 0, res.stderr);
    const first = fs.readFileSync(indexFile, 'utf8');
    assert.match(first, /人工摘要保留测试/);
    assert.equal(first.includes('\r'), false);

    res = runNode(script, path.join(root, 'tooling'));
    assert.equal(res.status, 0, res.stderr);
    const second = fs.readFileSync(indexFile, 'utf8');
    assert.equal(second, first);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('check-links: 从任意工作目录定位仓库根目录；无链接时失败', () => {
  const root = makeTempRepo();
  const emptyRoot = makeTempRepo();
  try {
    fs.writeFileSync(path.join(root, 'README.md'), '[doc](docs/a.md)\n');
    fs.writeFileSync(path.join(root, 'AGENTS.md'), '# Agents\n');
    fs.writeFileSync(path.join(root, 'docs/a.md'), '# A\n');
    let res = runNode(path.join(root, 'tooling/docs/check-links.mjs'), path.join(root, 'tooling'));
    assert.equal(res.status, 0, res.stderr);
    assert.match(res.stdout, /1 links checked across 3 files/);

    fs.writeFileSync(path.join(emptyRoot, 'README.md'), '# Readme\n');
    fs.writeFileSync(path.join(emptyRoot, 'AGENTS.md'), '# Agents\n');
    res = runNode(path.join(emptyRoot, 'tooling/docs/check-links.mjs'), path.join(emptyRoot, 'tooling'));
    assert.notEqual(res.status, 0);
    assert.match(res.stderr, /0 links scanned/);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
    fs.rmSync(emptyRoot, { recursive: true, force: true });
  }
});