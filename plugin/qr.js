/**
 * QR helpers for the pairing URI.
 *
 * The encoder is the vendored MIT library `qrcode-generator@2.0.4`
 * (`./vendor/qrcode.mjs`, upstream `dist/qrcode.mjs`), so this module has no
 * runtime dependency of its own.
 *
 * @module @local/vibelight-lamp/qr
 */

import qrcode from './vendor/qrcode.mjs'

/** Quiet zone in modules required by the QR specification. */
export const QUIET_ZONE = 4

/**
 * Build the pairing URI of `docs/PROTOCOL.md`.
 * @param {{ host: string, port: number, token: string, name: string }} endpoint - pairing facts.
 * @returns {string} `vibelight://pair?v=1&host=…&port=…&token=…&name=…`.
 */
export function pairingUri(endpoint) {
  const query = new URLSearchParams({
    v: '1',
    host: String(endpoint.host),
    port: String(endpoint.port),
    token: String(endpoint.token),
    name: String(endpoint.name),
  })
  return `vibelight://pair?${query.toString()}`
}

/**
 * Encode text as a QR matrix, byte mode, error-correction level M, smallest
 * version that fits.
 * @param {string} text - the payload.
 * @returns {{ size: number, rows: string[] }} rows of `'0'`/`'1'`, row-major.
 */
export function qrMatrix(text) {
  const qr = qrcode(0, 'M')
  qr.addData(text)
  qr.make()
  const size = qr.getModuleCount()
  const rows = []
  for (let row = 0; row < size; row += 1) {
    let line = ''
    for (let col = 0; col < size; col += 1) line += qr.isDark(row, col) ? '1' : '0'
    rows.push(line)
  }
  return { size, rows }
}

/**
 * Render the matrix as a self-contained SVG string: dark modules on a light
 * card with the specification's quiet zone.
 * @param {string} text - the payload.
 * @param {{ scale?: number, dark?: string, light?: string }} [options] - appearance.
 * @returns {{ svg: string, size: number }} the SVG document and module count.
 */
export function qrSvg(text, options = {}) {
  const scale = options.scale ?? 8
  const dark = options.dark ?? '#111827'
  const light = options.light ?? '#ffffff'
  const { size, rows } = qrMatrix(text)
  const extent = (size + QUIET_ZONE * 2) * scale
  const cells = []
  for (let row = 0; row < size; row += 1) {
    const line = rows[row]
    let col = 0
    while (col < size) {
      if (line[col] !== '1') {
        col += 1
        continue
      }
      let run = 1
      while (col + run < size && line[col + run] === '1') run += 1
      cells.push(
        `<rect x="${(col + QUIET_ZONE) * scale}" y="${(row + QUIET_ZONE) * scale}" `
        + `width="${run * scale}" height="${scale}"/>`,
      )
      col += run
    }
  }
  const svg = '<svg xmlns="http://www.w3.org/2000/svg" width="' + extent + '" height="' + extent + '" '
    + `viewBox="0 0 ${extent} ${extent}" shape-rendering="crispEdges" role="img">`
    + `<rect width="${extent}" height="${extent}" fill="${light}"/>`
    + `<g fill="${dark}">${cells.join('')}</g>`
    + '</svg>'
  return { svg, size }
}
