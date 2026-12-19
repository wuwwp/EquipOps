#!/usr/bin/env node
// Independent reference verifier for EquipOps canonicalization/hash golden vectors.
// It intentionally shares no code with the Java implementation.
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

class CanonError extends Error {
  constructor(kind, message) {
    super(message);
    this.kind = kind;
  }
}

function sha256Hex(bytes) {
  return crypto.createHash('sha256').update(bytes).digest('hex');
}

function compareCodePoints(a, b) {
  const aa = [...a];
  const bb = [...b];
  const n = Math.min(aa.length, bb.length);
  for (let i = 0; i < n; i++) {
    const ca = aa[i].codePointAt(0);
    const cb = bb[i].codePointAt(0);
    if (ca !== cb) return ca < cb ? -1 : 1;
  }
  return aa.length - bb.length;
}

function canonicalString(s) {
  let out = '"';
  for (const ch of s) {
    const cp = ch.codePointAt(0);
    if (ch === '"') out += '\\"';
    else if (ch === '\\') out += '\\\\';
    else if (ch === '\b') out += '\\b';
    else if (ch === '\f') out += '\\f';
    else if (ch === '\n') out += '\\n';
    else if (ch === '\r') out += '\\r';
    else if (ch === '\t') out += '\\t';
    else if (cp < 0x20) out += '\\u' + cp.toString(16).padStart(4, '0');
    else out += ch;
  }
  return out + '"';
}

function canonicalNumber(raw) {
  let negative = false;
  let text = raw;
  if (text.startsWith('-')) {
    negative = true;
    text = text.slice(1);
  }
  if (/[eE]/.test(text)) {
    throw new CanonError('EXPONENT_NOT_ALLOWED', `exponent is not allowed: ${raw}`);
  }
  const parts = text.split('.');
  if (parts.length > 2) {
    throw new CanonError('INVALID_JSON', `invalid number: ${raw}`);
  }
  let intPart = parts[0];
  let fracPart = parts.length === 2 ? parts[1] : '';
  if (!/^(0|[1-9][0-9]*)$/.test(intPart) || (parts.length === 2 && !/^[0-9]+$/.test(fracPart))) {
    throw new CanonError('INVALID_JSON', `invalid number: ${raw}`);
  }
  fracPart = fracPart.replace(/0+$/, '');
  const allZero = /^0+$/.test(intPart) && (fracPart === '' || /^0+$/.test(fracPart));
  if (allZero) {
    negative = false;
  }
  if (intPart.length > 12 || fracPart.length > 2) {
    throw new CanonError('DECIMAL_PRECISION_EXCEEDED', `decimal precision exceeded: ${raw}`);
  }
  return (negative ? '-' : '') + intPart + (fracPart.length > 0 ? '.' + fracPart : '');
}

class JsonReader {
  constructor(text) {
    this.s = text;
    this.i = 0;
  }

  parse() {
    this.ws();
    const value = this.value();
    this.ws();
    if (this.i !== this.s.length) {
      throw new CanonError('INVALID_JSON', 'trailing content after JSON value');
    }
    return value;
  }

  ws() {
    while (this.i < this.s.length) {
      const c = this.s[this.i];
      if (c === ' ' || c === '\t' || c === '\n' || c === '\r') this.i++;
      else break;
    }
  }

  value() {
    this.ws();
    if (this.i >= this.s.length) {
      throw new CanonError('INVALID_JSON', 'unexpected end of JSON');
    }
    const c = this.s[this.i];
    if (c === '{') return this.object();
    if (c === '[') return this.array();
    if (c === '"') return { type: 'string', value: this.string() };
    if (c === 't') return this.literal('true', { type: 'literal', value: 'true' });
    if (c === 'f') return this.literal('false', { type: 'literal', value: 'false' });
    if (c === 'n') return this.literal('null', { type: 'literal', value: 'null' });
    if (c === '-' || (c >= '0' && c <= '9')) return this.number();
    throw new CanonError('INVALID_JSON', `unexpected character at ${this.i}`);
  }

  literal(word, value) {
    if (!this.s.startsWith(word, this.i)) {
      throw new CanonError('INVALID_JSON', `invalid literal at ${this.i}`);
    }
    this.i += word.length;
    return value;
  }

  number() {
    const start = this.i;
    if (this.s[this.i] === '-') this.i++;
    if (this.i >= this.s.length) throw new CanonError('INVALID_JSON', 'invalid number');
    if (this.s[this.i] === '0') {
      this.i++;
      if (this.i < this.s.length && this.s[this.i] >= '0' && this.s[this.i] <= '9') {
        throw new CanonError('INVALID_JSON', 'leading zero in number');
      }
    } else if (this.s[this.i] >= '1' && this.s[this.i] <= '9') {
      while (this.i < this.s.length && this.s[this.i] >= '0' && this.s[this.i] <= '9') this.i++;
    } else {
      throw new CanonError('INVALID_JSON', 'invalid number');
    }
    if (this.i < this.s.length && this.s[this.i] === '.') {
      this.i++;
      if (this.i >= this.s.length || this.s[this.i] < '0' || this.s[this.i] > '9') {
        throw new CanonError('INVALID_JSON', 'invalid fraction');
      }
      while (this.i < this.s.length && this.s[this.i] >= '0' && this.s[this.i] <= '9') this.i++;
    }
    if (this.i < this.s.length && (this.s[this.i] === 'e' || this.s[this.i] === 'E')) {
      throw new CanonError('EXPONENT_NOT_ALLOWED', 'exponent is not allowed');
    }
    return { type: 'number', raw: this.s.slice(start, this.i) };
  }

  string() {
    this.i++; // opening quote
    let out = '';
    while (this.i < this.s.length) {
      const c = this.s[this.i++];
      if (c === '"') return out;
      if (c === '\\') {
        if (this.i >= this.s.length) throw new CanonError('INVALID_JSON', 'unterminated escape');
        const e = this.s[this.i++];
        if (e === '"') out += '"';
        else if (e === '\\') out += '\\';
        else if (e === '/') out += '/';
        else if (e === 'b') out += '\b';
        else if (e === 'f') out += '\f';
        else if (e === 'n') out += '\n';
        else if (e === 'r') out += '\r';
        else if (e === 't') out += '\t';
        else if (e === 'u') {
          const hex = this.s.slice(this.i, this.i + 4);
          if (!/^[0-9a-fA-F]{4}$/.test(hex)) throw new CanonError('INVALID_JSON', 'invalid unicode escape');
          this.i += 4;
          out += String.fromCharCode(parseInt(hex, 16));
        } else throw new CanonError('INVALID_JSON', 'invalid escape');
      } else if (c.charCodeAt(0) < 0x20) {
        throw new CanonError('INVALID_JSON', 'unescaped control character in string');
      } else {
        out += c;
      }
    }
    throw new CanonError('INVALID_JSON', 'unterminated string');
  }

  object() {
    this.i++; // {
    const map = new Map();
    this.ws();
    if (this.i < this.s.length && this.s[this.i] === '}') {
      this.i++;
      return { type: 'object', entries: [] };
    }
    while (true) {
      this.ws();
      if (this.i >= this.s.length || this.s[this.i] !== '"') {
        throw new CanonError('INVALID_JSON', 'expected object key');
      }
      const key = this.string();
      if (map.has(key)) {
        throw new CanonError('DUPLICATE_KEY', `duplicate object key: ${key}`);
      }
      this.ws();
      if (this.i >= this.s.length || this.s[this.i] !== ':') {
        throw new CanonError('INVALID_JSON', 'expected colon');
      }
      this.i++;
      const value = this.value();
      map.set(key, value);
      this.ws();
      if (this.i >= this.s.length) throw new CanonError('INVALID_JSON', 'unterminated object');
      const sep = this.s[this.i++];
      if (sep === ',') continue;
      if (sep === '}') break;
      throw new CanonError('INVALID_JSON', 'expected comma or closing brace');
    }
    return { type: 'object', entries: [...map.entries()] };
  }

  array() {
    this.i++; // [
    const items = [];
    this.ws();
    if (this.i < this.s.length && this.s[this.i] === ']') {
      this.i++;
      return { type: 'array', items };
    }
    while (true) {
      items.push(this.value());
      this.ws();
      if (this.i >= this.s.length) throw new CanonError('INVALID_JSON', 'unterminated array');
      const sep = this.s[this.i++];
      if (sep === ',') continue;
      if (sep === ']') break;
      throw new CanonError('INVALID_JSON', 'expected comma or closing bracket');
    }
    return { type: 'array', items };
  }
}

function renderCanonical(node) {
  switch (node.type) {
    case 'object': {
      const entries = [...node.entries].sort((a, b) => compareCodePoints(a[0], b[0]));
      return '{' + entries.map(([k, v]) => canonicalString(k) + ':' + renderCanonical(v)).join(',') + '}';
    }
    case 'array':
      return '[' + node.items.map(renderCanonical).join(',') + ']';
    case 'string':
      return canonicalString(node.value);
    case 'number':
      return canonicalNumber(node.raw);
    case 'literal':
      return node.value;
    default:
      throw new CanonError('INVALID_JSON', 'unknown node');
  }
}

export function canonicalizeJson(text) {
  if (text.startsWith('﻿')) {
    throw new CanonError('BOM', 'input must not start with BOM');
  }
  const node = new JsonReader(text).parse();
  return renderCanonical(node);
}

function isUnicodeWhitespace(cp) {
  return (
    (cp >= 0x0009 && cp <= 0x000d) ||
    cp === 0x0020 ||
    cp === 0x0085 ||
    cp === 0x00a0 ||
    cp === 0x1680 ||
    (cp >= 0x2000 && cp <= 0x200a) ||
    cp === 0x2028 ||
    cp === 0x2029 ||
    cp === 0x202f ||
    cp === 0x205f ||
    cp === 0x3000
  );
}

export function normalizeText(text) {
  if (text.startsWith('﻿')) {
    throw new CanonError('BOM', 'text input must not start with BOM');
  }
  const nfkc = text.normalize('NFKC');
  let result = '';
  let pendingSpace = false;
  let started = false;
  for (const ch of nfkc) {
    const cp = ch.codePointAt(0);
    if (isUnicodeWhitespace(cp)) {
      if (started) pendingSpace = true;
    } else {
      if (pendingSpace) result += ' ';
      result += ch;
      started = true;
      pendingSpace = false;
    }
  }
  return result;
}

function isHexDigit(c) {
  return /^[0-9a-fA-F]$/.test(c);
}

function percentDecodeStrict(s) {
  const bytes = [];
  for (let i = 0; i < s.length; ) {
    const ch = s[i];
    if (ch === '%') {
      if (i + 2 >= s.length || !isHexDigit(s[i + 1]) || !isHexDigit(s[i + 2])) {
        throw new CanonError('INVALID_QUERY_ENCODING', 'invalid percent encoding');
      }
      bytes.push(parseInt(s.slice(i + 1, i + 3), 16));
      i += 3;
    } else {
      const cp = s.codePointAt(i);
      const char = String.fromCodePoint(cp);
      for (const b of Buffer.from(char, 'utf8')) bytes.push(b);
      i += cp > 0xffff ? 2 : 1;
    }
  }
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(Uint8Array.from(bytes));
  } catch {
    throw new CanonError('INVALID_QUERY_ENCODING', 'invalid UTF-8 in query');
  }
}

function percentEncodeRfc3986(s) {
  const bytes = Buffer.from(s, 'utf8');
  let out = '';
  for (const b of bytes) {
    const c = String.fromCharCode(b);
    if (
      (b >= 0x41 && b <= 0x5a) ||
      (b >= 0x61 && b <= 0x7a) ||
      (b >= 0x30 && b <= 0x39) ||
      c === '-' || c === '.' || c === '_' || c === '~'
    ) {
      out += c;
    } else {
      out += '%' + b.toString(16).toUpperCase().padStart(2, '0');
    }
  }
  return out;
}

export function canonicalizeQuery(query) {
  if (query === '') return '';
  const entries = [];
  for (const segment of query.split('&')) {
    if (segment === '') continue;
    const eq = segment.indexOf('=');
    const rawKey = eq === -1 ? segment : segment.slice(0, eq);
    const rawValue = eq === -1 ? '' : segment.slice(eq + 1);
    const key = percentDecodeStrict(rawKey);
    const value = percentDecodeStrict(rawValue);
    entries.push({ key, value, index: entries.length });
  }
  entries.sort((a, b) => {
    const cmp = compareCodePoints(a.key, b.key);
    return cmp !== 0 ? cmp : a.index - b.index;
  });
  return entries
    .map((e) => `${percentEncodeRfc3986(e.key)}=${percentEncodeRfc3986(e.value)}`)
    .join('&');
}

export function computeRequestHash(input) {
  const method = input.method;
  const rawPath = input.path;
  if (typeof method !== 'string' || !/^[A-Z]+$/.test(method)) {
    throw new CanonError('INVALID_REQUEST_PART', 'method must be uppercase ASCII letters');
  }
  if (typeof rawPath !== 'string' || !rawPath.startsWith('/') || rawPath.includes('?') || rawPath.includes('#')) {
    throw new CanonError('INVALID_REQUEST_PART', 'path must start with / and contain no query/fragment');
  }
  const query = input.query ?? '';
  if (typeof query !== 'string' || query.startsWith('?') || query.startsWith('#')) {
    throw new CanonError('INVALID_REQUEST_PART', 'query must not include ? or #');
  }
  const canonicalQuery = canonicalizeQuery(query);
  let bodySegment = '';
  if (input.body !== undefined && input.body !== null) {
    if (typeof input.body !== 'string') {
      throw new CanonError('INVALID_REQUEST_PART', 'body must be a JSON string');
    }
    bodySegment = canonicalizeJson(input.body);
  }
  const material = `${method}\n${rawPath}\n${canonicalQuery}\n${bodySegment}`;
  return sha256Hex(Buffer.from(material, 'utf8'));
}

export function computeVectorHash(vector) {
  const input = vector.input;
  switch (vector.hash_kind) {
    case 'payload_hash':
      return sha256Hex(Buffer.from(canonicalizeJson(asString(input)), 'utf8'));
    case 'prompt_hash':
      return sha256Hex(Buffer.from(canonicalizeJson(asString(input)), 'utf8'));
    case 'text_hash':
    case 'excerpt_hash':
      return sha256Hex(Buffer.from(normalizeText(asString(input)), 'utf8'));
    case 'response_hash':
      return sha256Hex(Buffer.from(asString(input), 'utf8'));
    case 'file_hash': {
      if (typeof input !== 'string' || input.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(input)) {
        throw new CanonError('INVALID_REQUEST_PART', 'file_hash input must be even-length hex');
      }
      return sha256Hex(Buffer.from(input, 'hex'));
    }
    case 'request_hash':
      return computeRequestHash(input);
    default:
      throw new Error(`unknown hash_kind: ${vector.hash_kind}`);
  }
}

function asString(input) {
  if (typeof input !== 'string') throw new CanonError('INVALID_JSON', 'expected string input');
  return input;
}

export function verifyVector(vector) {
  try {
    const actual = computeVectorHash(vector);
    if (vector.expect_error) {
      return { ok: false, message: `expected error ${vector.error_kind}, but computed ${actual}` };
    }
    if (actual !== vector.expected_sha256) {
      return { ok: false, message: `expected ${vector.expected_sha256}, got ${actual}` };
    }
    return { ok: true };
  } catch (error) {
    if (!(error instanceof CanonError)) throw error;
    if (!vector.expect_error) {
      return { ok: false, message: `unexpected error ${error.kind}: ${error.message}` };
    }
    if (error.kind !== vector.error_kind) {
      return { ok: false, message: `expected error ${vector.error_kind}, got ${error.kind}: ${error.message}` };
    }
    return { ok: true };
  }
}

function main() {
  const scriptDir = path.dirname(fileURLToPath(import.meta.url));
  const vectorsPath = process.argv[2]
    ? path.resolve(process.argv[2])
    : path.resolve(scriptDir, '../tests/fixtures/hash/vectors.jsonl');
  const lines = fs.readFileSync(vectorsPath, 'utf8').split(/\r?\n/).filter((line) => line.trim() !== '');
  let failures = 0;
  let hashable = 0;
  let errors = 0;
  for (const line of lines) {
    const vector = JSON.parse(line);
    const result = verifyVector(vector);
    if (!result.ok) {
      failures++;
      console.error(`FAIL ${vector.id} (${vector.hash_kind}): ${result.message}`);
    } else if (vector.expect_error) {
      errors++;
    } else {
      hashable++;
    }
  }
  console.log(`Verified ${lines.length} vectors (${hashable} hashes, ${errors} rejected-input cases).`);
  if (lines.length < 20) {
    console.error(`Expected at least 20 vectors, got ${lines.length}`);
    failures++;
  }
  if (failures > 0) {
    console.error(`${failures} vector(s) failed.`);
    process.exit(1);
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  main();
}
