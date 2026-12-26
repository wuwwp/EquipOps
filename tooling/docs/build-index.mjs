import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '../..');
const indexFile = path.join(root, 'docs/INDEX.md');
const old = fs.existsSync(indexFile)
  ? fs.readFileSync(indexFile, 'utf8').replace(/\r\n?/g, '\n')
  : '';

// 解析旧 INDEX 表格行：按未转义、且不在行内代码跨度内的 `|` 分列，支持多反引号锚点。
function parseTableRow(line) {
  if (!line.startsWith('|') || !line.endsWith('|')) return null;
  const cells = [];
  let current = '';
  let fence = 0;
  for (let i = 1; i < line.length - 1; i += 1) {
    const ch = line[i];
    if (ch === '\\' && line[i + 1] === '|') {
      current += '\\|';
      i += 1;
      continue;
    }
    if (ch === '`') {
      let run = 1;
      while (line[i + run] === '`') run += 1;
      if (fence === 0) fence = run;
      else if (fence === run) fence = 0;
      current += line.slice(i, i + run);
      i += run - 1;
      continue;
    }
    if (ch === '|' && fence === 0) {
      cells.push(current.trim());
      current = '';
    } else {
      current += ch;
    }
  }
  cells.push(current.trim());
  return cells;
}

function unwrapTickCell(cell) {
  const m = /^(`+)([\s\S]*?)\1$/.exec(cell);
  if (!m) return cell.trim();
  return m[2].trim();
}

// 保留已有小节用途/阅读建议，避免重建时丢失人工整理内容。
const meta = new Map();
for (const line of old.split('\n')) {
  const cells = parseTableRow(line);
  if (!cells || cells.length !== 5) continue;
  const key = unwrapTickCell(cells[1]);
  if (!key.includes('#')) continue;
  meta.set(key, { purpose: cells[3], when: cells[4] });
}

// 已知过期/人工校准摘要：始终覆盖旧 INDEX 中的旧值，重建后写回 INDEX。
const sectionMetaOverrides = {
  'docs/permissions.md#3. 认证与 HTTP 状态码': {
    purpose: '服务端会话 Cookie/CSRF、Actor 一致性、安全基线、401/403/404/409 口径',
    when: '读：认证、错误码或安全相关任务；不读：纯业务查询字段裁剪',
  },
  'docs/testing.md#6.9 登录、JWT 与权限': {
    purpose: '历史标题保留（Context Pack 锚点兼容）；现行服务端会话/CSRF/Actor 与权限数据范围测试，JWT 仅历史语境',
    when: '读：认证/权限/数据范围任务；不读：其他任务',
  },
  'docs/archive/README.md#文件映射': {
    purpose: '归档文件与原位置、现行替代文档的映射表（新增归档须登记）',
    when: '读：查历史材料或确认归档替代关系时；不读：查现行实现',
  },
  'docs/frontend-design.md#5.5 后续协议扩展位': {
    purpose: '实时遥测 WebSocket 与只读 AI 卡片的现行协议/展示边界（已落地，不再只是预留）',
    when: '读：排查 WS/AI 前端集成时；不读：纯桌面表单页面',
  },
  'docs/frontend-design.md#7. 权限、数据范围与安全': {
    purpose: '前端路由/菜单权限、数据范围、会话 Cookie 与渲染安全（不保存认证凭证）',
    when: '读：实现权限/登录态时；不读：纯样式',
  },
  'docs/session-auth-design.md#11. 关联文档': {
    purpose: '关联文档索引（历史方案已归档到 docs/archive/plans/，现行依据为本文与 API/权限/测试文档）',
    when: '读：进入该主题前按需；不读：与当前任务无关的小节',
  },
  'docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#3. 校验结果': {
    purpose: '文档治理校验命令与结果记录（INDEX 44 个文档、链接 398/47、context-check 13 包、contract-check 44/23/21/4/27、docs 工具测试 2/2）',
    when: '读：复核本次文档治理或重跑校验命令时；不读：查业务规则',
  },
};
for (const [key, value] of Object.entries(sectionMetaOverrides)) meta.set(key, value);

const fileMeta = new Map();
{
  const re = /^####\s+`([^`]+)`\s*\n\n全文[^\n]*?用途：([^。]*?)。/gm;
  let m;
  while ((m = re.exec(old))) fileMeta.set(m[1], m[2].trim());
}

const defaultFileMeta = {
  'docs/architecture.md': '现行架构总览：11 个 Compose 服务、28 张 MySQL 表、端口、数据流、代码地图与实现边界',
  'docs/domain-enums.md': '现行领域枚举值：工单、设备、许可、备件、AI 等枚举取值（从 domain-model.md 拆出）',
  'docs/frontend-pages.md': '现行前端页面与扩展设计：桌面/H5 各页面、MQTT 大屏与只读 AI 卡片（从 frontend-design.md 页面设计章节拆分）',
  'docs/ai-assistant.md': '现行只读 AI 辅助诊断实现：入口/权限、组件链路、模型配置、检索许可、响应、审计、前端与边界',
  'docs/ai-sufficiency-judge.md': '现行生成前充分性裁判实现：输出校验、模型/超时/降级、审计与边界',
  'docs/ai-evaluation.md': '现行 AI 评测：题库、指标、基线、复跑命令与人工语义对齐',
  'docs/testing.md': '现行测试策略与验收基线：分层、Playwright 25 用例矩阵、运行命令、数据隔离与历史锚点',
  'docs/deployment.md': '现行部署与运维手册：Compose 11 服务、启动顺序、配置矩阵、日常操作、SSH 隧道与排障',
  'docs/data-license.md': '现行数据与许可：语料/许可见 manifest、SQLite 索引与 allowlist、脱敏边界与评测集',
  'docs/session-auth-design.md': '现行会话认证设计：服务端会话 Cookie、Header-only CSRF、Actor 一致性、WebSocket Cookie/Origin 鉴权与验收记录',
  'docs/INDEX.md': '文档地图',
};

// 这些文件摘要由工具维护；覆盖旧 INDEX 中可能过期的摘要。
for (const [f, summary] of Object.entries(defaultFileMeta)) fileMeta.set(f, summary);

function walk(dir, out = []) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) walk(full, out);
    else if (e.name.endsWith('.md')) out.push(path.relative(root, full).replace(/\\/g, '/'));
  }
  return out;
}

const files = walk(path.join(root, 'docs'))
  .filter((f) => f !== 'docs/INDEX.md')
  .sort();

function parse(file) {
  const lines = fs.readFileSync(path.join(root, file), 'utf8').split(/\r?\n/);
  if (lines.at(-1) === '') lines.pop();
  const hs = [];
  let fence = null;
  for (let i = 0; i < lines.length; i += 1) {
    const l = lines[i];
    const fm = /^\s*(`{3,}|~{3,})/.exec(l);
    if (fm) {
      const c = fm[1][0];
      if (!fence) fence = c;
      else if (c === fence) fence = null;
      continue;
    }
    if (fence) continue;
    const m = /^(#{1,6})\s+(.*?)\s*$/.exec(l);
    if (m) {
      const skipIndex = i > 0 && lines[i - 1].trim() === '<!-- index:skip -->';
      hs.push({ level: m[1].length, text: m[2].trim(), line: i + 1, index: i, skipIndex });
    }
  }
  return { lines, hs };
}

const esc = (s) => s.replace(/\|/g, '\\|');
function tickWrap(s) {
  const bt = String.fromCharCode(96);
  let max = 0;
  for (const m of s.matchAll(new RegExp(bt + '+', 'g'))) max = Math.max(max, m[0].length);
  const t = bt.repeat(max + 1);
  return t + s + (s.includes(bt) ? ' ' : '') + t;
}

function derivePurpose(doc, h) {
  const start = h.index + 1;
  let end = doc.lines.length;
  for (const n of doc.hs) {
    if (n.index > h.index && n.level <= h.level) {
      end = n.index;
      break;
    }
  }
  for (let i = start; i < end; i += 1) {
    const l = doc.lines[i].trim();
    if (!l || l.startsWith('|') || l.startsWith('```') || l.startsWith('---') || l.startsWith('<!--')) continue;
    let t = l
      .replace(/^[-*]\s+/, '')
      .replace(/^>\s*/, '')
      .replace(/^#{1,6}\s*/, '')
      .replace(/`/g, '')
      .trim();
    if (t.length > 72) t = t.slice(0, 72) + '…';
    if (t) return t;
  }
  return '该小节规则与说明';
}

const current = files.filter((f) => !f.startsWith('docs/archive/') || f === 'docs/archive/README.md');
const archived = files.filter((f) => f.startsWith('docs/archive/') && f !== 'docs/archive/README.md');
const out = [];
out.push('# EquipOps 文档索引（Docs Index）');
out.push('');
out.push('> 本文件：docs/INDEX.md。行号只是快照，标题锚点才是稳定标识。');
out.push('> 引用文档一律写反引号包裹的 `path#Heading`（标题文本与原文完全一致）；改文档后行号可能漂移，以标题匹配为准。本表由 `node tooling/docs/build-index.mjs` 生成，`node tooling/context-check/check.mjs` 校验锚点与覆盖，`node tooling/docs/check-links.mjs` 校验相对链接。');
out.push('> 小节“用途/何时读”已有条目会从旧 INDEX 保留（可手工修订后重建），新增小节自动摘录正文；标有 `<!-- index:skip -->` 的标题仅作历史兼容锚点，不进入索引。');
out.push('');
out.push('> 本文件小节锚点：');
out.push(['docs/INDEX.md#使用说明', 'docs/INDEX.md#现行文档', 'docs/INDEX.md#归档文档（历史快照，不随代码更新）'].map((x) => tickWrap(x)).join('、'));
out.push('');
out.push('## 使用说明');
out.push('');
out.push('- 先读当前工单的 `## Context Pack`，再按其中的 `path#Heading` 用 Grep 定位标题、Read 带 `offset`/`limit` 读取小节；协议见 `docs/agents/progressive-disclosure.md`。');
out.push('- 本文件不复制任何业务正文，只列文档地图：每个文件下逐个列出二级/三级标题原文、稳定锚点写法、起止行号、一句话用途与何时读/何时不读。');
out.push('- 行号范围为 `起始行–结束行`（含端点），结束于下一个同级或更高级标题之前；仅作快照参考。');
out.push('- 现行文档是当前实现与契约口径；`docs/archive/` 是历史快照，只用于追溯，不作为事实来源。');
out.push('');

function emitGroup(title, list) {
  out.push('## ' + title);
  out.push('');
  for (const f of list) {
    const doc = parse(f);
    const summary =
      fileMeta.get(f) ||
      defaultFileMeta[f] ||
      (f.startsWith('docs/archive/') ? '历史归档快照，仅用于追溯' : `${path.basename(f)} 文档`);
    out.push('#### ' + tickWrap(f));
    out.push('');
    out.push(`全文 ${doc.lines.length} 行。用途：${summary}。何时读：按需读对应小节（现行文档优先）。`);
    out.push('');
    const hs = doc.hs.filter((h) => !h.skipIndex && (h.level === 2 || h.level === 3));
    if (!hs.length) {
      out.push('（无二/三级标题）');
      out.push('');
      continue;
    }
    out.push('| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |');
    out.push('|---|---|---|---|---|');
    for (const h of hs) {
      let end = doc.lines.length;
      for (const n of doc.hs) {
        if (n.index > h.index && n.level <= h.level) {
          end = n.line - 1;
          break;
        }
      }
      const key = `${f}#${h.text}`;
      const m = meta.get(key);
      const purpose = m ? m.purpose : derivePurpose(doc, h);
      const when = m
        ? m.when
        : h.level === 2
          ? '读：进入该主题前按需；不读：与当前任务无关的小节'
          : '读：需要该小节规则时；不读：未涉及该子主题';
      out.push(`| ${esc(h.text)} | ${tickWrap(key)} | ${h.line}–${end} | ${esc(purpose)} | ${esc(when)} |`);
    }
    out.push('');
  }
}

emitGroup('现行文档', current);
emitGroup('归档文档（历史快照，不随代码更新）', archived);
fs.writeFileSync(indexFile, out.join('\n') + '\n');
console.log('generated INDEX for', files.length, 'files');