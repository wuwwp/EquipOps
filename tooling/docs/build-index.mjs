import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { INDEX_JSON_REL, INDEX_MD_REL, renderGenerated } from './lib.mjs';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(scriptDir, '../..');
const checkOnly = process.argv.includes('--check');
const { md, json, docs } = renderGenerated(root);

const metadataErrors = [];
for (const doc of docs) {
  if (doc.kind === 'archive' || doc.kind === 'archive-index') continue;
  if (!doc.meta) {
    metadataErrors.push(`${doc.path}: 缺少 <!-- doc-meta ... --> 元数据块`);
    continue;
  }
  if (doc.meta.error) metadataErrors.push(`${doc.path}: ${doc.meta.error}`);
  if (!doc.meta.summary) metadataErrors.push(`${doc.path}: doc-meta 缺少 summary`);
  if (!doc.meta.tags || doc.meta.tags.length === 0) metadataErrors.push(`${doc.path}: doc-meta 缺少 tags`);
}
if (metadataErrors.length > 0) {
  console.error(`doc metadata invalid (${metadataErrors.length}):`);
  for (const err of metadataErrors) console.error(`- ${err}`);
  process.exit(1);
}

const mdAbs = path.join(root, INDEX_MD_REL);
const jsonAbs = path.join(root, INDEX_JSON_REL);

if (checkOnly) {
  const problems = [];
  if (!fs.existsSync(mdAbs)) problems.push(`${INDEX_MD_REL} 不存在`);
  else if (fs.readFileSync(mdAbs, 'utf8').replace(/\r\n?/g, '\n') !== md) problems.push(`${INDEX_MD_REL} 过期`);
  if (!fs.existsSync(jsonAbs)) problems.push(`${INDEX_JSON_REL} 不存在`);
  else if (fs.readFileSync(jsonAbs, 'utf8').replace(/\r\n?/g, '\n') !== json) problems.push(`${INDEX_JSON_REL} 过期`);
  if (problems.length > 0) {
    console.error('index check FAILED:');
    for (const p of problems) console.error(`- ${p}`);
    console.error('运行 node tooling/docs/build-index.mjs 重新生成。');
    process.exit(1);
  }
  console.log(`index check OK: ${docs.length} docs, ${Buffer.byteLength(md)} B INDEX.md, ${Buffer.byteLength(json)} B index.json`);
} else {
  fs.writeFileSync(mdAbs, md);
  fs.writeFileSync(jsonAbs, json);
  console.log(
    `generated ${INDEX_MD_REL} (${Buffer.byteLength(md)} B) and ${INDEX_JSON_REL} (${Buffer.byteLength(json)} B) for ${docs.length} docs`,
  );
}