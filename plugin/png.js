/**
 * Minimal PNG writer for QR codes: the plugin has no image dependency, and a PNG is the
 * one format every image viewer will render — which is what you need to scan a pairing
 * code off the screen.
 */
import { deflateSync } from 'node:zlib'

const CRC_TABLE = (() => {
  const table = new Int32Array(256)
  for (let n = 0; n < 256; n += 1) {
    let c = n
    for (let k = 0; k < 8; k += 1) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
    table[n] = c
  }
  return table
})()

function crc32(buffer) {
  let c = -1
  for (let i = 0; i < buffer.length; i += 1) c = CRC_TABLE[(c ^ buffer[i]) & 0xff] ^ (c >>> 8)
  return (c ^ -1) >>> 0
}

function chunk(type, data) {
  const length = Buffer.alloc(4)
  length.writeUInt32BE(data.length)
  const name = Buffer.from(type, 'ascii')
  const crc = Buffer.alloc(4)
  crc.writeUInt32BE(crc32(Buffer.concat([name, data])))
  return Buffer.concat([length, name, data, crc])
}

/**
 * Render a QR matrix (array of "0101…" rows) as an 8-bit greyscale PNG.
 * @param {string[]} rows - the matrix, one string of "0"/"1" per row.
 * @param {{ scale?: number, quiet?: number }} [options] - module size and quiet zone.
 * @returns {Buffer} the PNG file bytes.
 */
export function matrixToPng(rows, options = {}) {
  const scale = Math.max(2, options.scale ?? 10)
  const quiet = Math.max(0, options.quiet ?? 4)
  const modules = rows.length
  const size = (modules + quiet * 2) * scale
  const stride = size + 1 // one filter byte per row
  const raw = Buffer.alloc(stride * size, 0xff)
  for (let y = 0; y < size; y += 1) {
    raw[y * stride] = 0 // filter: none
    const my = Math.floor(y / scale) - quiet
    if (my < 0 || my >= modules) continue
    const row = rows[my]
    for (let x = 0; x < size; x += 1) {
      const mx = Math.floor(x / scale) - quiet
      if (mx < 0 || mx >= modules) continue
      if (row[mx] === '1') raw[y * stride + 1 + x] = 0x00
    }
  }

  const header = Buffer.alloc(13)
  header.writeUInt32BE(size, 0)
  header.writeUInt32BE(size, 4)
  header[8] = 8 // bit depth
  header[9] = 0 // colour type: greyscale
  header[10] = 0 // deflate
  header[11] = 0 // adaptive filtering
  header[12] = 0 // no interlace

  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', header),
    chunk('IDAT', deflateSync(raw, { level: 9 })),
    chunk('IEND', Buffer.alloc(0)),
  ])
}
