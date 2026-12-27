import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const toolsDir = path.dirname(fileURLToPath(import.meta.url));
const copyFiles = ['lib.mjs', 'build-index.mjs', 'check-links.mjs', 'find.mjs'];

function makeTempRepo() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'equipops-docs-tool-'));
  fs.mkdirSync(path.join(root, 'tooling/docs'), { recursive: true });
  fs.mkdirSync(path.join(root, 'docs'), { recursive: true });
  for (const name of copyFiles) {
    fs.copyFileSync(path.join(toolsDir, name), path.join(root, 'tooling/docs', name));
  }
  return root;
}

function runNode(script, cwd, args = []) {
  return spawnSync(process.execPath, [script, ...args], { cwd, encoding: 'utf8' });
}

function writeSample(root) {
  fs.writeFileSync(
    path.join(root, 'docs/sample.md'),
    [
      '# Sample',
      '',
      '<!-- doc-meta',
      'summary: 示例文档，用于验证索引生成。',
      'tags: sample, docs',
      '-->',
      '',
      '## A `code` heading',
      '',
      '第一行用途。',
      '',
      '## Plain section',
      '',
      '第二行用途。',
      '',
    ].join('\n'),
  );
  fs.mkdirSync(path.join(root, 'docs/playbooks'), { recursive: true });
  fs.writeFileSync(
    path.join(root, 'docs/playbooks/demo.md'),
    [
      '# Demo Playbook',
      '',
      '<!-- doc-meta',
      'summary: 演示 playbook 检索。',
      'tags: playbook, demo',
      '-->',
      '',
      '## 适用任务',
      '',
      '演示。',
      '',
    ].join('\n'),
  );
  fs.mkdirSync(path.join(root, 'docs/archive'), { recursive: true });
  fs.writeFileSync(
    path.join(root, 'docs/archive/old.md'),
    '# Old\n\n## Legacy section\n\n历史内容。\n',
  );
}

test('build-index: 生成紧凑 INDEX.md 与 index.json，--check 能发现过期且生成幂等', () => {
  const root = makeTempRepo();
  try {
    writeSample(root);
    const script = path.join(root, 'tooling/docs/build-index.mjs');
    let res = runNode(script, path.join(root, 'tooling'));
    assert.equal(res.status, 0, res.stderr);

    const md = fs.readFileSync(path.join(root, 'docs/INDEX.md'), 'utf8');
    const json = JSON.parse(fs.readFileSync(path.join(root, 'docs/index.json'), 'utf8'));
    assert.match(md, /\[sample\.md\]\(sample\.md\)/);
    assert.match(md, /示例文档，用于验证索引生成/);
    assert.doesNotMatch(md, /####/);
    assert.doesNotMatch(md, /Legacy section/);
    assert.equal(json.schemaVersion, 1);
    const sample = json.docs.find((d) => d.path === 'docs/sample.md');
    assert.equal(sample.kind, 'current');
    assert.equal(sample.summary, '示例文档，用于验证索引生成。');
    assert.ok(sample.sections.some((s) => s.heading === 'A `code` heading'));
    assert.equal(json.docs.find((d) => d.path === 'docs/playbooks/demo.md').kind, 'playbook');
    assert.equal(json.docs.find((d) => d.path === 'docs/archive/old.md').kind, 'archive');

    res = runNode(script, path.join(root, 'tooling'), ['--check']);
    assert.equal(res.status, 0, res.stderr);
    const first = fs.readFileSync(path.join(root, 'docs/INDEX.md'), 'utf8');
    res = runNode(script, path.join(root, 'tooling'));
    assert.equal(res.status, 0, res.stderr);
    assert.equal(fs.readFileSync(path.join(root, 'docs/INDEX.md'), 'utf8'), first);

    fs.appendFileSync(path.join(root, 'docs/sample.md'), '\n## Added section\n\n新增。\n');
    res = runNode(script, path.join(root, 'tooling'), ['--check']);
    assert.notEqual(res.status, 0);
    assert.match(res.stderr, /过期/);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('build-index: 现行文档缺少 doc-meta 时失败', () => {
  const root = makeTempRepo();
  try {
    writeSample(root);
    fs.writeFileSync(path.join(root, 'docs/no-meta.md'), '# No Meta\n\n## A\n\n正文。\n');
    const res = runNode(path.join(root, 'tooling/docs/build-index.mjs'), path.join(root, 'tooling'));
    assert.notEqual(res.status, 0);
    assert.match(res.stderr, /缺少 <!-- doc-meta/);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('find: 检索锚点与摘要，默认排除归档，--archive 包含归档', () => {
  const root = makeTempRepo();
  try {
    writeSample(root);
    const build = path.join(root, 'tooling/docs/build-index.mjs');
    const find = path.join(root, 'tooling/docs/find.mjs');
    assert.equal(runNode(build, root).status, 0);

    let res = runNode(find, root, ['Plain', 'section']);
    assert.equal(res.status, 0, res.stderr);
    assert.match(res.stdout, /docs\/sample\.md#Plain section/);

    res = runNode(find, root, ['Legacy']);
    assert.equal(res.status, 0, res.stderr);
    assert.doesNotMatch(res.stdout, /Legacy section/);

    res = runNode(find, root, ['Legacy', '--archive']);
    assert.equal(res.status, 0, res.stderr);
    assert.match(res.stdout, /docs\/archive\/old\.md#Legacy section/);

    res = runNode(find, root, ['--list']);
    assert.match(res.stdout, /docs\/playbooks\/demo\.md \[playbook\]/);
    assert.doesNotMatch(res.stdout, /docs\/archive\/old\.md/);

    fs.mkdirSync(path.join(root, 'docs/api'), { recursive: true });
    fs.writeFileSync(
      path.join(root, 'docs/api/work-orders.md'),
      '# Work Orders\n\n<!-- doc-meta\nsummary: 现行工单接口。\ntags: api, work-order\n-->\n\n## 4.2 工单（现行实现）\n\n正文。\n',
    );
    fs.writeFileSync(
      path.join(root, 'docs/api/work-orders-future.md'),
      '# Work Orders Future\n\n<!-- doc-meta\nsummary: 后续未实现工单设计。\ntags: api, work-order, future\n-->\n\n## 4.2 工单（后续未实现设计）\n\n正文。\n',
    );
    assert.equal(runNode(build, root).status, 0);
    res = runNode(find, root, ['工单']);
    assert.equal(res.status, 0, res.stderr);
    assert.ok(
      res.stdout.indexOf('work-orders.md#') >= 0 &&
        res.stdout.indexOf('work-orders.md#') < res.stdout.indexOf('work-orders-future.md#'),
      '现行工单接口应排在后续未实现设计之前',
    );

    res = runNode(find, root, ['工单', '--archive']);
    assert.equal(res.status, 0, res.stderr);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('check-links: 从任意工作目录定位仓库根目录；覆盖嵌套 AGENTS；无链接时失败', () => {
  const root = makeTempRepo();
  const emptyRoot = makeTempRepo();
  try {
    fs.writeFileSync(path.join(root, 'README.md'), '[doc](docs/a.md)\n');
    fs.writeFileSync(path.join(root, 'AGENTS.md'), '# Agents\n');
    fs.mkdirSync(path.join(root, 'backend'), { recursive: true });
    fs.writeFileSync(path.join(root, 'backend/AGENTS.md'), '[a](../docs/a.md)\n');
    fs.writeFileSync(path.join(root, 'docs/a.md'), '# A\n');
    let res = runNode(path.join(root, 'tooling/docs/check-links.mjs'), path.join(root, 'tooling'));
    assert.equal(res.status, 0, res.stderr);
    assert.match(res.stdout, /2 links checked across 4 files/);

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