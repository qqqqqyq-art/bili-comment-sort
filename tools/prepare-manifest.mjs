import { writeFileSync } from 'node:fs';
import { openZip } from './apk-zip.mjs';

const ORIGINAL = 'tv.danmaku.bili';
const CLONE = 'tv.danmaku.bili.local';
const LABEL = '哔哩哔哩 · 自用版';
const ABSENT = 0xffffffff;
const START_ELEMENT = 0x0102;
const STRING = 3;

function length8(bytes, at) {
  const first = bytes[at];
  return (first & 0x80) ? [((first & 127) << 8) | bytes[at + 1], at + 2] : [first, at + 1];
}

function readPool(chunk) {
  const header = chunk.readUInt16LE(2);
  const count = chunk.readUInt32LE(8);
  const styles = chunk.readUInt32LE(12);
  const flags = chunk.readUInt32LE(16);
  const start = chunk.readUInt32LE(20);
  const styleStart = chunk.readUInt32LE(24);
  const utf8 = Boolean(flags & 0x100);
  const offsets = Array.from({ length: count }, (_, i) => chunk.readUInt32LE(header + 4 * i));
  const strings = offsets.map(offset => {
    const at = start + offset;
    if (utf8) {
      const [, sizeAt] = length8(chunk, at);
      const [size, dataAt] = length8(chunk, sizeAt);
      return chunk.toString('utf8', dataAt, dataAt + size);
    }
    const size = chunk.readUInt16LE(at);
    if (!(size & 0x8000)) return chunk.toString('utf16le', at + 2, at + 2 + size * 2);
    const count = ((size & 0x7fff) << 16) | chunk.readUInt16LE(at + 2);
    return chunk.toString('utf16le', at + 4, at + 4 + count * 2);
  });

  const newStrings = [];
  const newIndices = new Map();
  function add(value) {
    if (newIndices.has(value)) return newIndices.get(value);
    const index = strings.length + newStrings.length;
    newStrings.push(value);
    newIndices.set(value, index);
    return index;
  }

  function encodeLength8(length) {
    if (length < 128) return Buffer.from([length]);
    if (length < 32768) return Buffer.from([0x80 | (length >>> 8), length & 255]);
    throw new Error('AXML string exceeds supported length');
  }

  function write() {
    const base = chunk.subarray(start, styleStart || chunk.length);
    let nextOffset = base.length;
    const stringsBuffer = [base];
    for (const value of newStrings) {
      const data = Buffer.from(value, utf8 ? 'utf8' : 'utf16le');
      const encoded = utf8
        ? Buffer.concat([encodeLength8(value.length), encodeLength8(data.length), data, Buffer.alloc(1)])
        : Buffer.concat([Buffer.from([value.length & 255, value.length >>> 8]), data, Buffer.alloc(2)]);
      offsets.push(nextOffset);
      nextOffset += encoded.length;
      stringsBuffer.push(encoded);
    }
    stringsBuffer.push(Buffer.alloc((4 - (nextOffset % 4)) % 4));
    const newData = Buffer.concat(stringsBuffer);
    const table = Buffer.alloc(offsets.length * 4);
    offsets.forEach((offset, i) => table.writeUInt32LE(offset, i * 4));
    const styleOffsets = chunk.subarray(header + count * 4, header + (count + styles) * 4);
    const styleData = styleStart ? chunk.subarray(styleStart) : Buffer.alloc(0);
    const prefix = Buffer.from(chunk.subarray(0, header));
    const newStart = prefix.length + table.length + styleOffsets.length;
    prefix.writeUInt32LE(newStart + newData.length + styleData.length, 4);
    prefix.writeUInt32LE(offsets.length, 8);
    prefix.writeUInt32LE(flags & ~1, 16);
    prefix.writeUInt32LE(newStart, 20);
    prefix.writeUInt32LE(styleStart ? newStart + newData.length : 0, 24);
    return Buffer.concat([prefix, table, styleOffsets, newData, styleData]);
  }

  return { strings, add, write };
}

function cloneManifest(original) {
  const rootSize = original.readUInt16LE(2);
  const chunks = [];
  for (let at = rootSize; at < original.length;) {
    const length = original.readUInt32LE(at + 4);
    if (length < 8 || at + length > original.length) throw new Error('Invalid binary manifest chunk');
    chunks.push(Buffer.from(original.subarray(at, at + length)));
    at += length;
  }
  const poolIndex = chunks.findIndex(c => c.readUInt16LE(0) === 1);
  if (poolIndex < 0) throw new Error('Manifest string pool missing');
  const pool = readPool(chunks[poolIndex]);
  const elements = chunks.filter(c => c.readUInt16LE(0) === START_ELEMENT).map(c => {
    const tag = pool.strings[c.readUInt32LE(20)];
    const attributes = [];
    const first = 16 + c.readUInt16LE(24);
    const size = c.readUInt16LE(26);
    for (let index = 0; index < c.readUInt16LE(28); index++) {
      const offset = first + index * size;
      const key = pool.strings[c.readUInt32LE(offset + 4)];
      const raw = c.readUInt32LE(offset + 8);
      const type = c[offset + 15];
      const data = c.readUInt32LE(offset + 16);
      const value = type === STRING ? pool.strings[raw === ABSENT ? data : raw] : undefined;
      attributes.push({ key, type, data, value, offset });
    }
    return { c, tag, attributes };
  });
  const get = (element, field) => element.attributes.find(attribute => attribute.key === field);
  const packageAttr = get(elements.find(element => element.tag === 'manifest'), 'package');
  if (packageAttr?.value !== ORIGINAL) throw new Error('Unexpected original application ID');
  if (elements[0].attributes.some(a => a.key === 'sharedUserId')) throw new Error('Shared Android UID requires a separate compatibility check');

  const aliases = new Map();
  const permissions = new Set();
  const authorities = new Set();
  function addAlias(old) {
    if (!old || aliases.has(old)) return;
    const replacement = old.startsWith(ORIGINAL + '.')
      ? CLONE + old.slice(ORIGINAL.length)
      : old + '.bililocal';
    aliases.set(old, replacement);
  }
  for (const e of elements) {
    if (e.tag === 'provider') {
      for (const value of (get(e, 'authorities')?.value ?? '').split(';').filter(Boolean)) {
        authorities.add(value);
        addAlias(value);
      }
    }
    if (['permission', 'permission-tree', 'permission-group'].includes(e.tag)) {
      const name = get(e, 'name')?.value;
      if (name) {
        permissions.add(name);
        addAlias(name);
      }
    }
  }
  const labels = new Set();
  const application = elements.find(e => e.tag === 'application');
  const originalLabel = get(application, 'label');
  if (!originalLabel) throw new Error('Application label missing');
  if (originalLabel.type === 1) labels.add(originalLabel.data);
  let attrsChanged = 0;
  function set(e, a, value) {
    const index = pool.add(value);
    e.c.writeUInt32LE(index, a.offset + 8);
    e.c[a.offset + 15] = STRING;
    e.c.writeUInt32LE(index, a.offset + 16);
    attrsChanged++;
  }
  const componentTags = new Set(['application', 'activity', 'activity-alias', 'receiver', 'service', 'provider', 'instrumentation']);
  const classAttrs = new Set(['targetActivity', 'parentActivityName', 'backupAgent', 'appComponentFactory', 'manageSpaceActivity', 'zygotePreloadName']);
  const scopedAttrs = new Set(['process', 'taskAffinity', 'targetPackage']);
  const permissionAttrs = new Set(['permission', 'readPermission', 'writePermission', 'permissionGroup']);
  for (const e of elements) {
    for (const a of e.attributes) {
      if (a === packageAttr) {
        set(e, a, CLONE);
      } else if (a.key === 'label' && (e.tag === 'application' || (a.type === 1 && labels.has(a.data)))) {
        set(e, a, LABEL);
      } else if (a.key === 'authorities' && e.tag === 'provider' && a.value) {
        set(e, a, a.value.split(';').map(name => aliases.get(name) ?? name).join(';'));
      } else if (permissionAttrs.has(a.key) || (a.key === 'name' && /^(?:uses-)?permission(?:-|$)/.test(e.tag))) {
        if (aliases.has(a.value)) set(e, a, aliases.get(a.value));
      } else if (scopedAttrs.has(a.key) && (a.value === ORIGINAL || a.value?.startsWith(ORIGINAL + '.'))) {
        set(e, a, CLONE + a.value.slice(ORIGINAL.length));
      } else if (a.value && ((a.key === 'name' && componentTags.has(e.tag)) || classAttrs.has(a.key))) {
        if (a.value.startsWith('.')) set(e, a, ORIGINAL + a.value);
        else if (!a.value.includes('.')) set(e, a, ORIGINAL + '.' + a.value);
      }
    }
  }
  chunks[poolIndex] = pool.write();
  const root = Buffer.from(original.subarray(0, rootSize));
  root.writeUInt32LE(rootSize + chunks.reduce((size, chunk) => size + chunk.length, 0), 4);
  if (!authorities.size || !permissions.size) throw new Error('Could not inspect manifest collision keys');
  return { binary: Buffer.concat([root, ...chunks]), authorities, permissions, attrsChanged };
}

const [apkPath, outputPath] = process.argv.slice(2);
if (!apkPath || !outputPath || process.argv.length !== 4) {
  throw new Error('Expected an original APK and output manifest path');
}
const result = cloneManifest(openZip(apkPath).get('AndroidManifest.xml'));
writeFileSync(outputPath, result.binary);
console.log(`Updated ${result.attrsChanged} manifest attributes for ${CLONE}`);
