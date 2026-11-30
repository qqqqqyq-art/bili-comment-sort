import { readFileSync } from 'node:fs';
import { inflateRawSync } from 'node:zlib';

export function openZip(path) {
  const bytes = readFileSync(path);
  let directoryEnd = bytes.length - 22;
  while (directoryEnd >= Math.max(0, bytes.length - 65557)) {
    if (bytes.readUInt32LE(directoryEnd) === 0x06054b50 &&
        directoryEnd + 22 + bytes.readUInt16LE(directoryEnd + 20) === bytes.length) break;
    directoryEnd--;
  }
  if (directoryEnd < Math.max(0, bytes.length - 65557)) throw new Error('ZIP end record missing');

  const members = new Map();
  const count = bytes.readUInt16LE(directoryEnd + 10);
  let offset = bytes.readUInt32LE(directoryEnd + 16);
  for (let index = 0; index < count; index++) {
    if (bytes.readUInt32LE(offset) !== 0x02014b50) throw new Error('Bad ZIP central directory');
    const nameSize = bytes.readUInt16LE(offset + 28);
    const extraSize = bytes.readUInt16LE(offset + 30);
    const commentSize = bytes.readUInt16LE(offset + 32);
    const name = bytes.toString('utf8', offset + 46, offset + 46 + nameSize);
    members.set(name, {
      method: bytes.readUInt16LE(offset + 10),
      packed: bytes.readUInt32LE(offset + 20),
      offset: bytes.readUInt32LE(offset + 42)
    });
    offset += 46 + nameSize + extraSize + commentSize;
  }

  return {
    names: [...members.keys()],
    get(name) {
      const member = members.get(name);
      if (!member) throw new Error(`ZIP member missing: ${name}`);
      const { method, packed, offset } = member;
      if (bytes.readUInt32LE(offset) !== 0x04034b50) throw new Error(`Bad ZIP entry: ${name}`);
      const start = offset + 30 + bytes.readUInt16LE(offset + 26) + bytes.readUInt16LE(offset + 28);
      const body = bytes.subarray(start, start + packed);
      if (method === 0) return body;
      if (method === 8) return inflateRawSync(body);
      throw new Error(`Unsupported compression method ${method} for ${name}`);
    }
  };
}
