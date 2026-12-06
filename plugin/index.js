/**
 * VibeLight lamp — Host half.
 *
 * Runs the TCP server of `docs/PROTOCOL.md` on port 8791, mirrors Harness agent
 * activity onto the phone's light, and exposes `lamp_state`, `lamp_ask`,
 * `lamp_notify`, and `lamp_status` to the model. The browser half (`client.js`)
 * renders the pairing card in Settings.
 *
 * @module @local/vibelight-lamp
 */

import net from 'node:net'
import http from 'node:http'
import os from 'node:os'
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { spawn } from 'node:child_process'

import z from '@deepseek-ai/schemastery'
import { defineTool, ToolArgsError } from '@deepseek-ai/dsh-tools'

import { pairingUri, qrMatrix, qrSvg } from './qr.js'
import { matrixToPng } from './png.js'

/** Stable plugin row identity. */
export const name = 'vibelight-lamp'

/** Services this plugin needs before it activates. */
export const inject = ['tools']

/** Token alphabet required by `docs/PROTOCOL.md`. */
const TOKEN_ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'

/** The light states of `docs/PROTOCOL.md`, plus `done` for a finished task's band. */
const STATES = Object.freeze(['idle', 'working', 'attention', 'done'])

/** How long a finished task keeps its band on screen. */
const DONE_TTL_MS = 10 * 60 * 1000

/** Loopback peer addresses, including the IPv6-mapped form Node reports. */
const LOOPBACK = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1', '0:0:0:0:0:0:0:1'])

/** Largest accepted protocol line before the peer is dropped. */
const MAX_LINE_BYTES = 64 * 1024

/** Plugin row configuration. */
export const Config = z.object({
  /** TCP port the phone connects to (`docs/PROTOCOL.md` uses 8791). */
  port: z.natural().default(8791),
  /** Loopback-only HTTP port that feeds the Settings card; 8792 matches the client default. */
  panelPort: z.natural().default(8792),
  /** Mirror `agent/status` onto the light. */
  auto: z.boolean().default(true),
  /** Explicit adb executable; empty means search the environment. */
  adbPath: z.string().default(''),
  /** Force the LAN address in the pairing URI; empty picks the best local IPv4. */
  lanHost: z.string().default(''),
  /** Pairing token; empty uses the one generated once and persisted. */
  token: z.string().default(''),
  /** How long `lamp_ask` waits for the phone's `answer`. */
  askTimeoutMs: z.natural().default(120_000),
  /** Keepalive `ping` period. */
  pingIntervalMs: z.natural().default(5_000),
  /** Drop a peer after this much silence. */
  idleTimeoutMs: z.natural().default(20_000),
  /**
   * While no phone is connected, re-assert `adb reverse` on this interval. The route
   * disappears when the cable is re-enumerated or the adb server restarts (an overnight
   * disconnect does exactly that), and the phone cannot reconnect on its own.
   */
  usbWatchdogMs: z.natural().default(45_000),
})

/**
 * Resolve the logger API without assuming it exists.
 * @param {import('@deepseek-ai/cordis').Context} ctx - plugin context.
 * @returns {{ info: Function, warn: Function, error: Function }} logger facade.
 */
function createLogger(ctx) {
  try {
    const logger = typeof ctx.logger === 'function' ? ctx.logger('vibelight-lamp') : ctx.logger
    if (logger && typeof logger.info === 'function') {
      return {
        info: (message) => logger.info(String(message)),
        warn: (message) => (typeof logger.warn === 'function' ? logger.warn(String(message)) : logger.info(String(message))),
        error: (message) => (typeof logger.error === 'function' ? logger.error(String(message)) : logger.info(String(message))),
      }
    }
  } catch {
    // fall through to console
  }
  return {
    info: (message) => console.log('[vibelight-lamp] ' + message),
    warn: (message) => console.warn('[vibelight-lamp] ' + message),
    error: (message) => console.error('[vibelight-lamp] ' + message),
  }
}

/**
 * Directory that holds the persisted token. The DSH profile directory is the
 * documented fallback when no storage service is confirmed.
 * @returns {string} absolute directory path.
 */
function stateDirectory() {
  const base = process.env.DSH_PROFILE_DIR || process.env.DSH_HOME || path.join(os.homedir(), '.dsh')
  return path.join(base, 'vibelight-lamp')
}

/**
 * Read the persisted token, or generate and persist a new one.
 * @param {{ warn: Function }} log - logger.
 * @returns {string} 16 characters of `[A-Za-z0-9]`.
 */
function loadOrCreateToken(log) {
  const directory = stateDirectory()
  const file = path.join(directory, 'state.json')
  try {
    const parsed = JSON.parse(fs.readFileSync(file, 'utf8'))
    if (typeof parsed?.token === 'string' && /^[A-Za-z0-9]{16}$/.test(parsed.token)) return parsed.token
  } catch {
    // missing or unreadable: generate below
  }
  let token = ''
  for (const byte of crypto.randomBytes(16)) token += TOKEN_ALPHABET[byte % TOKEN_ALPHABET.length]
  try {
    fs.mkdirSync(directory, { recursive: true })
    const temporary = file + '.' + process.pid + '.tmp'
    fs.writeFileSync(temporary, JSON.stringify({ token, createdAt: new Date().toISOString() }, null, 2), { mode: 0o600 })
    fs.renameSync(temporary, file)
  } catch (error) {
    log.warn('cannot persist the pairing token to ' + file + ': ' + (error?.message ?? error))
  }
  return token
}

/**
 * Virtual-adapter names that never reach a phone.
 */
const VIRTUAL_ADAPTER = /(vethernet|hyper-v|wsl|loopback|virtualbox|vmware|docker|tailscale|zerotier|radmin|hamachi|tap-|tun)/i

/**
 * Pick the IPv4 address a phone on the same LAN can reach.
 * @param {string} [override] - `config.lanHost`, used verbatim when set.
 * @returns {string} dotted address, or `127.0.0.1` when none exists.
 */
function lanAddress(override) {
  if (typeof override === 'string' && /^\d{1,3}(\.\d{1,3}){3}$/.test(override)) return override
  const interfaces = os.networkInterfaces()
  const candidates = []
  for (const [name, entries] of Object.entries(interfaces)) {
    for (const entry of entries ?? []) {
      if (entry.family !== 'IPv4' && entry.family !== 4) continue
      if (entry.internal) continue
      const address = entry.address
      if (address.startsWith('169.254.')) continue
      let rank = 3
      if (address.startsWith('192.168.')) rank = 0
      else if (address.startsWith('10.')) rank = 1
      else if (/^172\.(1[6-9]|2\d|3[01])\./.test(address)) rank = 2
      if (VIRTUAL_ADAPTER.test(name)) rank += 10
      candidates.push({ address, rank })
    }
  }
  candidates.sort((left, right) => left.rank - right.rank)
  return candidates[0]?.address ?? '127.0.0.1'
}

/**
 * Serialize one protocol line.
 * @param {unknown} message - JSON-compatible message.
 * @returns {string} newline-terminated JSON.
 */
function line(message) {
  return JSON.stringify(message) + '\n'
}

/**
 * Candidate adb executables, in priority order.
 * @param {string} configured - `config.adbPath`.
 * @returns {string[]} existing candidates.
 */
function adbCandidates(configured) {
  const list = []
  if (configured) list.push(configured)
  for (const key of ['ANDROID_HOME', 'ANDROID_SDK_ROOT']) {
    const value = process.env[key]
    if (value) list.push(path.join(value, 'platform-tools', process.platform === 'win32' ? 'adb.exe' : 'adb'))
  }
  const localAppData = process.env.LOCALAPPDATA
  if (localAppData) list.push(path.join(localAppData, 'Android', 'Sdk', 'platform-tools', 'adb.exe'))
  list.push(path.join(os.homedir(), 'AppData', 'Local', 'Android', 'Sdk', 'platform-tools', 'adb.exe'))
  list.push('C:\\Android\\platform-tools\\adb.exe')
  list.push('/usr/local/bin/adb')
  list.push('/usr/bin/adb')
  return list
}

/**
 * Locate adb on this machine.
 * @param {string} configured - `config.adbPath`.
 * @returns {string | undefined} the first existing candidate.
 */
function findAdb(configured) {
  for (const candidate of adbCandidates(configured)) {
    try {
      if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) return candidate
    } catch {
      // ignore and continue
    }
  }
  return undefined
}

/**
 * Run adb once with a hard timeout.
 * @param {string} executable - adb path.
 * @param {string[]} args - arguments.
 * @param {number} timeoutMs - kill the child after this delay.
 * @returns {Promise<{ ok: boolean, code: number | null, stdout: string, stderr: string }>} outcome.
 */
function runAdb(executable, args, timeoutMs = 6_000) {
  return new Promise((resolve) => {
    let settled = false
    let child
    const finish = (result) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      resolve(result)
    }
    const timer = setTimeout(() => {
      try {
        child?.kill()
      } catch {
        // ignore
      }
      finish({ ok: false, code: null, stdout: '', stderr: 'timeout' })
    }, timeoutMs)
    try {
      child = spawn(executable, args, { windowsHide: true })
    } catch (error) {
      finish({ ok: false, code: null, stdout: '', stderr: String(error?.message ?? error) })
      return
    }
    let stdout = ''
    let stderr = ''
    child.stdout?.on('data', (chunk) => { stdout += String(chunk) })
    child.stderr?.on('data', (chunk) => { stderr += String(chunk) })
    child.on('error', (error) => finish({ ok: false, code: null, stdout, stderr: String(error?.message ?? error) }))
    child.on('close', (code) => finish({ ok: code === 0, code, stdout, stderr }))
  })
}

/**
 * The lamp runtime: protocol server, phone state, panel feed, and tools.
 */
class Lamp {
  /**
   * @param {object} options - resolved configuration and helpers.
   * @param {ReturnType<typeof Config>} options.config - validated row config.
   * @param {{ info: Function, warn: Function, error: Function }} options.log - logger.
   * @param {() => number} options.runningAgents - live running-agent count.
   */
  constructor({ config, log, runningAgents }) {
    this.config = config
    this.log = log
    this.runningAgents = runningAgents
    this.token = /^[A-Za-z0-9]{16}$/.test(config.token ?? '') ? config.token : loadOrCreateToken(log)
    this.serverName = os.hostname() || 'vibelight-pc'
    this.version = '1.0.0'
    this.state = 'idle'
    this.message = ''
    this.phone = null
    this.peers = new Map()
    this.askSeq = 0
    this.pendingAsk = null
    /** Per-task bands last pushed to the phone, top to bottom. */
    this.lanes = []
    /** Re-sync hook the host installs so a settled question restores the bands. */
    this.syncHook = null
    this.usb = { attempted: false, ok: false, reason: 'not-attempted', adb: null, devices: [] }
    this.server = null
    this.panel = null
    this.panelV6 = null
    this.pingTimer = null
    this.usbWatchdog = null
    this.usbBusy = false
    this.lastDelivery = null
    this.listenError = null
  }

  /** @returns {number} the TCP port in use. */
  get port() {
    return this.config.port
  }

  /**
   * Current LAN pairing facts.
   * @returns {{ host: string, port: number, token: string, name: string, url: string }} pairing.
   */
  pairing() {
    const host = lanAddress(this.config.lanHost)
    const facts = { host, port: this.port, token: this.token, name: this.serverName }
    return { ...facts, url: pairingUri(facts) }
  }

  /**
   * The authenticated peer to address for targeted messages.
   *
   * Broadcasts reach every authenticated peer, but targeted sends (state replays,
   * `ask`) must land on the one that is actually talking to us. Several sockets can
   * exist at once — an `adb reverse` tunnel may keep a dead phone-side socket alive
   * without ever delivering a FIN — so prefer the peer we heard from most recently
   * instead of the first entry in insertion order.
   * @returns {object | undefined} peer record.
   */
  activePeer() {
    let best
    for (const peer of this.peers.values()) {
      if (!peer.authed) continue
      if (peer.socket.destroyed) continue
      if (!best || (peer.lastSeen ?? 0) >= (best.lastSeen ?? 0)) best = peer
    }
    return best
  }

  /**
   * Identify the transport of a remote address.
   * @param {string | undefined} address - `socket.remoteAddress`.
   * @returns {'usb' | 'lan'} transport.
   */
  transportOf(address) {
    return LOOPBACK.has(address ?? '') ? 'usb' : 'lan'
  }

  /**
   * Send one protocol message to one peer.
   * @param {object} peer - peer record.
   * @param {unknown} message - protocol message.
   * @returns {boolean} whether the write was accepted.
   */
  send(peer, message) {
    try {
      if (peer.socket.destroyed) return false
      peer.socket.write(line(message))
      return true
    } catch (error) {
      this.log.warn('write failed: ' + (error?.message ?? error))
      return false
    }
  }

  /**
   * Broadcast one protocol message to every authenticated peer.
   * @param {unknown} message - protocol message.
   * @returns {number} peers the message reached.
   */
  broadcast(message) {
    let delivered = 0
    for (const peer of this.peers.values()) if (peer.authed && this.send(peer, message)) delivered += 1
    return delivered
  }

  /**
   * Set the light state and push it to the phone.
   * @param {'idle' | 'working' | 'attention'} state - next state.
   * @param {string} [message] - short text under the light; omitted clears it.
   * @returns {{ state: string, message: string, delivered: number, connected: boolean }} outcome.
   */
  setState(state, message = '') {
    const next = STATES.includes(state) ? state : 'idle'
    this.state = next
    this.message = typeof message === 'string' ? message : ''
    const payload = { t: 'state', state: next }
    if (this.message) payload.message = this.message
    const delivered = this.broadcast(payload)
    this.lastDelivery = { at: Date.now(), delivered }
    return { state: next, message: this.message, delivered, connected: delivered > 0 }
  }

  /**
   * Push a `notify` (phone vibrates and flashes).
   * @param {string} kind - notification kind.
   * @param {string} [message] - short text.
   * @returns {{ delivered: number, connected: boolean }} outcome.
   */
  notify(kind, message = '') {
    const payload = { t: 'notify', kind }
    if (message) payload.message = message
    const delivered = this.broadcast(payload)
    return { delivered, connected: delivered > 0 }
  }

  /** @returns {object} the `lanes` protocol message for the current bands. */
  lanesPayload() {
    return {
      t: 'lanes',
      lanes: this.lanes.map((lane) => (lane.label
        ? { id: lane.id, state: lane.state, label: lane.label }
        : { id: lane.id, state: lane.state })),
    }
  }

  /**
   * Replace the per-task bands. Each band is one horizontal slice of the phone screen;
   * the phone keeps a `done` band for ten minutes on its own.
   * @param {Array<{ id?: string, state: string, label?: string }>} lanes - bands, top to bottom.
   * @returns {{ count: number, delivered: number, connected: boolean }} outcome.
   */
  setLanes(lanes) {
    this.lanes = (Array.isArray(lanes) ? lanes : []).map((lane, index) => ({
      id: String(lane?.id ?? 'lane-' + index),
      state: STATES.includes(lane?.state) ? lane.state : 'idle',
      label: String(lane?.label ?? ''),
    }))
    const delivered = this.broadcast(this.lanesPayload())
    this.lastDelivery = { at: Date.now(), delivered }
    return { count: this.lanes.length, delivered, connected: delivered > 0 }
  }

  /**
   * Start the protocol server, the panel feed, and the keepalive timer.
   * @returns {void}
   */
  start() {
    this.server = net.createServer((socket) => this.accept(socket))
    this.server.on('error', (error) => {
      this.listenError = String(error?.message ?? error)
      this.log.error('TCP server on port ' + this.port + ': ' + this.listenError)
    })
    try {
      this.server.listen(this.port, '0.0.0.0', () => {
        this.log.info('listening on 0.0.0.0:' + this.port)
      })
    } catch (error) {
      this.listenError = String(error?.message ?? error)
      this.log.error('cannot listen on port ' + this.port + ': ' + this.listenError)
    }
    this.startPanel()
    this.pingTimer = setInterval(() => this.tick(), Math.max(1_000, this.config.pingIntervalMs))
    this.pingTimer.unref?.()
    this.startUsbWatchdog()
  }

  /** Keepalive and silence policing. @returns {void} */
  tick() {
    const now = Date.now()
    for (const peer of [...this.peers.values()]) {
      if (!peer.authed) {
        this.dropPeer(peer, 'handshake-timeout')
        continue
      }
      if (now - peer.lastSeen > this.config.idleTimeoutMs) {
        this.dropPeer(peer, 'idle-timeout')
        continue
      }
      this.send(peer, { t: 'ping', ts: now })
    }
  }

  /**
   * Accept one inbound connection.
   * @param {net.Socket} socket - the peer socket.
   * @returns {void}
   */
  accept(socket) {
    const peer = {
      socket,
      address: socket.remoteAddress,
      transport: this.transportOf(socket.remoteAddress),
      authed: false,
      trusted: false,
      buffer: '',
      lastSeen: Date.now(),
      device: null,
    }
    this.peers.set(socket, peer)
    socket.setNoDelay?.(true)
    socket.setEncoding('utf8')
    const helloTimer = setTimeout(() => {
      if (!peer.authed) this.dropPeer(peer, 'no-hello')
    }, 10_000)
    helloTimer.unref?.()
    socket.on('data', (chunk) => {
      peer.lastSeen = Date.now()
      peer.buffer += chunk
      if (peer.buffer.length > MAX_LINE_BYTES) {
        this.dropPeer(peer, 'line-too-long')
        return
      }
      let index = peer.buffer.indexOf('\n')
      while (index !== -1) {
        const raw = peer.buffer.slice(0, index).trim()
        peer.buffer = peer.buffer.slice(index + 1)
        if (raw) this.receive(peer, raw)
        if (!this.peers.has(socket)) return
        index = peer.buffer.indexOf('\n')
      }
    })
    socket.on('error', (error) => {
      this.log.warn('socket error from ' + String(peer.address) + ': ' + (error?.message ?? error))
      this.dropPeer(peer, 'socket-error')
    })
    socket.on('close', () => {
      clearTimeout(helloTimer)
      this.peers.delete(socket)
    })
  }

  /**
   * Drop and close one peer.
   * @param {object} peer - peer record.
   * @param {string} reason - why, for the log.
   * @returns {void}
   */
  dropPeer(peer, reason) {
    this.peers.delete(peer.socket)
    try {
      peer.socket.destroy()
    } catch {
      // ignore
    }
    if (peer.authed) this.log.info('peer dropped (' + reason + ')')
  }

  /**
   * Handle one received protocol line.
   * @param {object} peer - peer record.
   * @param {string} raw - one JSON line.
   * @returns {void}
   */
  receive(peer, raw) {
    let message
    try {
      message = JSON.parse(raw)
    } catch {
      this.deny(peer, 'malformed')
      return
    }
    if (!message || typeof message !== 'object' || typeof message.t !== 'string') {
      this.deny(peer, 'malformed')
      return
    }
    if (!peer.authed) {
      if (message.t === 'hello') {
        this.hello(peer, message)
        return
      }
      this.deny(peer, 'malformed')
      return
    }
    switch (message.t) {
      case 'ping':
        this.send(peer, { t: 'pong', ts: Date.now() })
        break
      case 'pong':
      case 'ack':
        break
      case 'status':
        this.phone = {
          name: peer.device?.name ?? this.phone?.name ?? '',
          model: peer.device?.model ?? '',
          android: peer.device?.android ?? '',
          battery: typeof message.battery === 'number' ? message.battery : null,
          screenOn: typeof message.screenOn === 'boolean' ? message.screenOn : null,
          state: typeof message.state === 'string' ? message.state : null,
          at: Date.now(),
        }
        break
      case 'answer':
        this.answer(message)
        break
      default:
        break
    }
  }

  /**
   * Reject a peer with `denied` and close the socket.
   * @param {object} peer - peer record.
   * @param {'bad-token' | 'busy' | 'bad-version' | 'malformed'} reason - protocol reason.
   * @returns {void}
   */
  deny(peer, reason) {
    this.send(peer, { t: 'denied', reason })
    this.peers.delete(peer.socket)
    try {
      peer.socket.end()
    } catch {
      // ignore
    }
    setTimeout(() => {
      try {
        peer.socket.destroy()
      } catch {
        // ignore
      }
    }, 200).unref?.()
  }

  /**
   * Evaluate the handshake.
   * @param {object} peer - peer record.
   * @param {Record<string, unknown>} message - the `hello` payload.
   * @returns {void}
   */
  hello(peer, message) {
    if (message.v !== 1) {
      this.deny(peer, 'bad-version')
      return
    }
    const trusted = LOOPBACK.has(peer.address ?? '')
    if (!trusted && message.token !== this.token) {
      this.deny(peer, 'bad-token')
      return
    }
    const current = this.activePeer()
    if (current && current !== peer) {
      // USB wins over LAN so a phone never flaps between its two routes.
      if (current.transport === 'usb' && peer.transport === 'lan') {
        this.deny(peer, 'busy')
        return
      }
      this.deny(current, 'busy')
    }
    peer.authed = true
    peer.trusted = trusted
    peer.device = typeof message.device === 'object' && message.device !== null ? message.device : {}
    this.phone = {
      name: String(peer.device.name ?? ''),
      model: String(peer.device.model ?? ''),
      android: String(peer.device.android ?? ''),
      battery: this.phone?.battery ?? null,
      screenOn: this.phone?.screenOn ?? null,
      state: this.phone?.state ?? null,
      at: Date.now(),
    }
    this.send(peer, {
      t: 'welcome',
      v: 1,
      server: { name: this.serverName, version: this.version },
      state: this.state,
      trusted,
    })
    if (this.message) this.send(peer, { t: 'state', state: this.state, message: this.message })
    // a phone that reconnects must see the task bands again
    if (this.lanes.length > 0) this.send(peer, this.lanesPayload())
    // a phone that reconnects while a question is open must still see it
    if (this.pendingAsk?.payload) this.send(peer, this.pendingAsk.payload)
    this.log.info('peer paired over ' + peer.transport + ' as ' + (this.phone.name || 'unknown device'))
  }

  /**
   * Resolve a pending `lamp_ask` from the phone's `answer`.
   * @param {Record<string, unknown>} message - the `answer` payload.
   * @returns {void}
   */
  answer(message) {
    const pending = this.pendingAsk
    if (!pending || pending.id !== message.id) {
      this.log.warn('ignored answer for an unknown question')
      return
    }
    const option = typeof message.option === 'string' ? message.option : null
    pending.settle({
      answered: option !== null,
      option,
      dismissed: message.dismissed === true || option === null,
      reason: null,
      id: pending.id,
    })
  }

  /**
   * Ask the phone for a decision.
   * @param {{ title: string, detail?: string, options: Array<{ id: string, label: string }> }} question - the question.
   * @param {AbortSignal} [signal] - caller cancellation.
   * @returns {Promise<{ answered: boolean, option: string | null, dismissed: boolean, reason: string | null, id: string }>} outcome.
   */
  async ask(question, signal) {
    const peer = this.activePeer()
    if (!peer) {
      return { answered: false, option: null, dismissed: false, reason: 'offline', id: '' }
    }
    if (this.pendingAsk) {
      return { answered: false, option: null, dismissed: false, reason: 'offline', id: '' }
    }
    this.askSeq += 1
    const id = 'q-' + this.askSeq
    const previous = this.state
    const previousMessage = this.message
    this.setState('attention', question.title)
    const payload = { t: 'ask', id, title: question.title }
    if (question.detail) payload.detail = question.detail
    payload.options = question.options
    // Broadcast rather than target one socket: several tunnels can exist at once and a
    // stale `adb reverse` socket would silently swallow a targeted write.
    const delivered = this.broadcast(payload) > 0
    if (!delivered) {
      this.setState(previous, previousMessage)
      return { answered: false, option: null, dismissed: false, reason: 'offline', id }
    }
    return await new Promise((resolve) => {
      let settled = false
      const finish = (result) => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        signal?.removeEventListener?.('abort', onAbort)
        this.pendingAsk = null
        if (typeof this.syncHook === 'function') this.syncHook()
        else this.setState(this.runningAgents() > 0 ? 'working' : 'idle', '')
        resolve(result)
      }
      const timer = setTimeout(() => {
        finish({ answered: false, option: null, dismissed: false, reason: 'timeout', id })
      }, Math.max(1_000, this.config.askTimeoutMs))
      timer.unref?.()
      const onAbort = () => {
        finish({ answered: false, option: null, dismissed: false, reason: 'aborted', id })
      }
      if (signal?.aborted) {
        onAbort()
        return
      }
      signal?.addEventListener?.('abort', onAbort, { once: true })
      this.pendingAsk = { id, settle: finish, payload }
    })
  }

  /**
   * Serve the Settings card's data on loopback only.
   * @returns {void}
   */
  startPanel() {
    const port = this.config.panelPort
    const handler = (request, response) => {
      const origin = request.headers.origin ?? '*'
      const headers = {
        'access-control-allow-origin': origin,
        'access-control-allow-methods': 'GET, OPTIONS',
        'access-control-allow-headers': 'content-type',
        'cache-control': 'no-store',
        'content-type': 'application/json; charset=utf-8',
      }
      if (request.method === 'OPTIONS') {
        response.writeHead(204, headers)
        response.end()
        return
      }
      const pathname = new URL(request.url ?? '/', 'http://127.0.0.1').pathname
      if (pathname !== '/v1/panel' && pathname !== '/v1/health') {
        response.writeHead(404, headers)
        response.end(JSON.stringify({ error: 'not-found' }))
        return
      }
      const body = pathname === '/v1/health' ? { ok: true } : this.snapshot({ matrix: true })
      response.writeHead(200, headers)
      response.end(JSON.stringify(body))
    }
    this.panel = http.createServer(handler)
    this.panel.on('error', (error) => {
      this.log.warn('panel feed on 127.0.0.1:' + port + ' unavailable: ' + (error?.message ?? error))
    })
    try {
      this.panel.listen(port, '127.0.0.1', () => {
        this.log.info('panel feed on http://127.0.0.1:' + port + '/v1/panel')
      })
    } catch (error) {
      this.log.warn('cannot serve the panel feed: ' + (error?.message ?? error))
    }
    // Browsers resolve "localhost" to ::1 first. Listen there as well, so the page works
    // whichever loopback family it picks; both listeners stay off the network.
    try {
      this.panelV6 = http.createServer(handler)
      this.panelV6.on('error', () => {
        // IPv6 loopback is not always available; the IPv4 listener is enough then.
      })
      this.panelV6.listen(port, '::1')
    } catch {
      // ignore: the IPv4 listener still serves the panel
    }
  }

  /**
   * The facts the agent tool and the Settings card both report.
   * @param {{ matrix?: boolean }} [options] - include the QR matrix (panel) or the SVG.
   * @returns {Record<string, unknown>} snapshot.
   */
  snapshot(options = {}) {
    const peer = this.activePeer()
    const pairing = this.pairing()
    const phone = peer
      ? {
        name: peer.device?.name ?? '',
        model: peer.device?.model ?? '',
        android: peer.device?.android ?? '',
        battery: this.phone?.battery ?? null,
        screenOn: this.phone?.screenOn ?? null,
        state: this.phone?.state ?? null,
      }
      : null
    const base = {
      connected: Boolean(peer),
      peer: peer ? String(peer.address ?? '') : null,
      transport: peer ? peer.transport : null,
      state: this.state,
      message: this.message,
      phone,
      pairing: { url: pairing.url, lanHost: pairing.host, port: pairing.port, qrSvg: null, qr: null },
      auto: this.config.auto,
      agents: { running: this.runningAgents() },
      ask: this.pendingAsk ? { id: this.pendingAsk.id } : null,
      adb: this.usb,
      server: { name: this.serverName, version: this.version, port: this.port, panelPort: this.config.panelPort, listenError: this.listenError },
      lastDelivery: this.lastDelivery,
    }
    if (options.matrix) {
      try {
        const matrix = qrMatrix(pairing.url)
        base.pairing.qr = matrix
      } catch (error) {
        this.log.warn('cannot encode the pairing QR: ' + (error?.message ?? error))
      }
    }
    return base
  }

  /**
   * Locate adb, require exactly one attached device, then add the reverse route.
   * @returns {Promise<{ attempted: boolean, ok: boolean, reason: string, adb: string | null, devices: string[] }>} outcome.
   */
  async setupUsb() {
    const previous = this.usb?.reason
    this.usb = { attempted: true, ok: false, reason: 'adb-not-found', adb: null, devices: [] }
    const executable = findAdb(this.config.adbPath)
    if (!executable) {
      // the watchdog retries this; log it once per state change, not every tick
      if (previous !== 'adb-not-found') {
        this.log.info('adb not found; the LAN pairing path stays available')
      }
      return this.usb
    }
    this.usb.adb = executable
    const devices = await runAdb(executable, ['devices'])
    if (!devices.ok) {
      this.usb.reason = 'adb-failed'
      this.log.warn('adb devices failed: ' + (devices.stderr || devices.stdout).trim())
      return this.usb
    }
    const attached = devices.stdout
      .split('\n')
      .slice(1)
      .map((rule) => rule.trim().split(/\s+/))
      .filter((parts) => parts.length >= 2 && parts[1] === 'device')
      .map((parts) => parts[0])
    this.usb.devices = attached
    if (attached.length !== 1) {
      this.usb.reason = attached.length === 0 ? 'no-device' : 'multiple-devices'
      this.log.info('adb reverse skipped: ' + this.usb.reason)
      return this.usb
    }
    const reverse = await runAdb(executable, ['reverse', 'tcp:' + this.port, 'tcp:' + this.port])
    if (!reverse.ok) {
      this.usb.reason = 'reverse-failed'
      this.log.warn('adb reverse failed: ' + (reverse.stderr || reverse.stdout).trim())
      return this.usb
    }
    this.usb.ok = true
    this.usb.reason = 'reverse-active'
    this.log.info('adb reverse tcp:' + this.port + ' is active for ' + attached[0])
    return this.usb
  }

  /**
   * Safety net for the USB path: `adb reverse` is per-connection, so a re-enumerated
   * cable or a restarted adb server silently drops it. While nothing is connected,
   * re-assert it every [config.usbWatchdogMs].
   * @returns {void}
   */
  startUsbWatchdog() {
    if (this.usbWatchdog || !this.config.usbWatchdogMs) return
    this.usbWatchdog = setInterval(() => {
      if (this.usbBusy || this.activePeer()) return
      this.usbBusy = true
      Promise.resolve(this.setupUsb())
        .catch(() => {})
        .finally(() => {
          this.usbBusy = false
        })
    }, this.config.usbWatchdogMs)
    this.usbWatchdog.unref?.()
  }

  /** Release every server and socket. @returns {void} */
  stop() {
    if (this.pingTimer) clearInterval(this.pingTimer)
    this.pingTimer = null
    if (this.usbWatchdog) clearInterval(this.usbWatchdog)
    this.usbWatchdog = null
    for (const peer of [...this.peers.values()]) this.dropPeer(peer, 'shutdown')
    try {
      this.server?.close()
    } catch {
      // ignore
    }
    try {
      this.panel?.close()
    } catch {
      // ignore
    }
    try {
      this.panelV6?.close()
    } catch {
      // ignore
    }
    this.server = null
    this.panel = null
    this.panelV6 = null
  }
}

/**
 * Activate the lamp.
 * @param {import('@deepseek-ai/cordis').Context} ctx - plugin context.
 * @param {ReturnType<typeof Config>} config - validated row config.
 * @returns {void}
 */
export function apply(ctx, config) {
  const log = createLogger(ctx)
  const running = new Set()
  let resolved
  try {
    resolved = Config(config ?? {})
  } catch (error) {
    log.warn('row config rejected; falling back to defaults: ' + (error?.message ?? error))
    resolved = Config({})
  }
  const lamp = new Lamp({ config: resolved, log, runningAgents: () => running.size })

  ctx.effect(() => {
    lamp.start()
    return () => lamp.stop()
  }, 'vibelight-lamp: servers')

  let wasRunning = false
  let laneSeq = 0
  const laneState = new Map()

  /** Recompute the bands: running tasks first, finished ones after, ten minute TTL. */
  const syncLanes = () => {
    if (!resolved.auto) return
    const now = Date.now()
    for (const [agent, lane] of laneState) {
      if (lane.state === 'done' && now - lane.doneAt > DONE_TTL_MS) laneState.delete(agent)
    }
    const all = [...laneState.values()]
    lamp.setLanes([
      ...all.filter((lane) => lane.state !== 'done'),
      ...all.filter((lane) => lane.state === 'done'),
    ])
  }

  // a settled question must restore the task bands, not collapse to one colour
  lamp.syncHook = () => {
    if (resolved.auto) syncLanes()
    else lamp.setState(lamp.runningAgents() > 0 ? 'working' : 'idle', '')
  }

  ctx.on('agent/status', ({ agent, status }) => {
    if (status === 'running') {
      running.add(agent)
      const lane = laneState.get(agent) ?? {
        id: 'a' + (++laneSeq),
        label: '任务 ' + laneSeq,
        state: 'working',
        doneAt: 0,
      }
      lane.state = 'working'
      lane.doneAt = 0
      laneState.set(agent, lane)
      wasRunning = true
    } else {
      running.delete(agent)
      const lane = laneState.get(agent)
      if (lane && lane.state !== 'done') {
        lane.state = 'done'
        lane.doneAt = Date.now()
      }
    }
    if (!resolved.auto) return
    // while a question owns the screen, leave the bands alone
    if (lamp.pendingAsk) return
    syncLanes()
    if (status === 'idle' && wasRunning && running.size === 0) {
      wasRunning = false
      const result = lamp.notify('task_done', '')
      if (!result.connected) log.info('task finished while no phone was connected')
    }
  })

  ctx.on('agent/disposed', ({ agent }) => {
    running.delete(agent)
  })

  ctx.tools.register(defineTool({
    name: 'lamp_state',
    description: 'Set the VibeLight phone lamp: idle (green), working (blue), or attention (red), with optional text under the light.',
    parameters: {
      state: { type: 'string', required: true, enum: ['idle', 'working', 'attention'], description: 'Light state to show on the phone.' },
      message: { type: 'string', description: 'Short text shown under the light; omit or leave empty to clear it.' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean' },
          state: { type: 'string', enum: ['idle', 'working', 'attention'] },
          message: { type: 'string' },
          connected: { type: 'boolean' },
          delivered: { type: 'number' },
          transport: { type: 'json' },
          peer: { type: 'json' },
        },
      },
      render: (_args, value) => [{
        type: 'text',
        text: 'lamp ' + value.state + (value.message ? ' (' + value.message + ')' : '')
          + (value.connected ? ' — phone ' + String(value.transport ?? '').toUpperCase() + ' connected' : ' — no phone connected'),
      }],
    },
    execute(args) {
      const message = typeof args.message === 'string' ? args.message : ''
      const result = lamp.setState(args.state, message)
      const peer = lamp.activePeer()
      return {
        ok: true,
        state: result.state,
        message: result.message,
        connected: result.connected,
        delivered: result.delivered,
        transport: peer ? peer.transport : null,
        peer: peer ? String(peer.address ?? '') : null,
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'lamp_lanes',
    description: 'Split the phone screen into equal horizontal bands, one per task, each with its own light colour. A finished task keeps its band for ten minutes.',
    parameters: {
      lanes: {
        type: 'array',
        required: true,
        description: 'Bands from top to bottom, one per task.',
        items: {
          type: 'object',
          additionalProperties: false,
          properties: {
            id: { type: 'string', description: 'Stable task id; reuse it so the band keeps its identity.' },
            state: {
              type: 'string',
              required: true,
              enum: ['idle', 'working', 'attention', 'done'],
              description: 'Colour of this band.',
            },
            label: { type: 'string', description: 'Optional task name.' },
          },
        },
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean' },
          count: { type: 'number' },
          connected: { type: 'boolean' },
          delivered: { type: 'number' },
          lanes: {
            type: 'array',
            items: {
              type: 'object',
              additionalProperties: false,
              properties: { id: { type: 'string' }, state: { type: 'string' } },
            },
          },
        },
      },
      render: (_args, value) => [{
        type: 'text',
        text: 'lanes: ' + value.count + ' (' + value.lanes.map((lane) => lane.state).join(', ') + ')'
          + (value.connected ? ' — phone connected' : ' — no phone connected'),
      }],
    },
    execute(args) {
      const result = lamp.setLanes(args.lanes)
      return {
        ok: true,
        count: result.count,
        connected: result.connected,
        delivered: result.delivered,
        lanes: lamp.lanes.map((lane) => ({ id: lane.id, state: lane.state })),
      }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'lamp_qr',
    description: 'Save the LAN pairing QR code as a PNG the phone can scan. Use this when the settings panel with the QR is not visible.',
    parameters: {
      path: { type: 'string', description: 'Where to write the PNG; defaults to pairing-qr.png in the current directory.' },
      scale: { type: 'number', description: 'Pixels per QR module, 4–20 (default 10).' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean' },
          path: { type: 'string' },
          url: { type: 'string' },
          bytes: { type: 'number' },
          modules: { type: 'number' },
        },
      },
      render: (_args, value) => [{
        type: 'text',
        text: 'pairing QR saved: ' + value.path + ' (' + value.modules + 'x' + value.modules + ' modules, ' + value.bytes + ' bytes)',
      }],
    },
    execute(args) {
      const scale = Math.min(20, Math.max(4, Number(args.scale) || 10))
      const target = path.resolve(args.path || 'pairing-qr.png')
      const pairing = lamp.pairing()
      const { rows } = qrMatrix(pairing.url)
      const png = matrixToPng(rows, { scale })
      fs.mkdirSync(path.dirname(target), { recursive: true })
      fs.writeFileSync(target, png)
      return { ok: true, path: target, url: pairing.url, bytes: png.length, modules: rows.length }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'lamp_ask',
    description: 'Ask the user a question on the phone (red light + options) and wait for the answer. Use this to reach the user while away from the keyboard.',
    parameters: {
      title: { type: 'string', required: true, description: 'The question, shown as the light message.' },
      detail: { type: 'string', description: 'Optional detail under the title.' },
      options: {
        type: 'array',
        required: true,
        items: {
          type: 'object',
          additionalProperties: false,
          properties: {
            id: { type: 'string', required: true },
            label: { type: 'string', required: true },
          },
        },
        description: 'Choices the user can tap, in display order.',
      },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          answered: { type: 'boolean' },
          option: { type: 'json' },
          dismissed: { type: 'boolean' },
          reason: { type: 'json' },
          id: { type: 'string' },
        },
      },
      render: (_args, value) => [{
        type: 'text',
        text: value.answered
          ? 'answered: ' + String(value.option)
          : 'not answered: ' + String(value.reason ?? 'unknown') + (value.dismissed ? ' (dismissed)' : ''),
      }],
    },
    async execute(args, exec) {
      const options = Array.isArray(args.options) ? args.options : []
      if (options.length < 2) throw new ToolArgsError(['options: at least two choices are required'])
      for (const option of options) {
        if (typeof option?.id !== 'string' || option.id === '') throw new ToolArgsError(['options: every choice needs a non-empty id'])
        if (typeof option?.label !== 'string' || option.label === '') throw new ToolArgsError(['options: every choice needs a non-empty label'])
      }
      return await lamp.ask({ title: args.title, detail: args.detail, options: options.map((option) => ({ id: option.id, label: option.label })) }, exec.signal)
    },
  }))

  ctx.tools.register(defineTool({
    name: 'lamp_notify',
    description: 'Make the phone vibrate and flash to signal that a task finished.',
    parameters: {
      kind: { type: 'string', required: true, enum: ['task_done'], description: 'Notification kind; task_done is the only kind in v1.' },
      message: { type: 'string', description: 'Optional short text for the notification.' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          ok: { type: 'boolean' },
          kind: { type: 'string' },
          message: { type: 'string' },
          connected: { type: 'boolean' },
          delivered: { type: 'number' },
        },
      },
      render: (_args, value) => [{
        type: 'text',
        text: value.connected ? 'phone notified' : 'no phone connected; notification not shown',
      }],
    },
    execute(args) {
      const message = typeof args.message === 'string' ? args.message : ''
      const result = lamp.notify(args.kind, message)
      return { ok: true, kind: args.kind, message, connected: result.connected, delivered: result.delivered }
    },
  }))

  ctx.tools.register(defineTool({
    name: 'lamp_status',
    description: 'Report the VibeLight phone connection, light state, phone status, pairing URI, and USB (adb reverse) state. Pass console: true to also get the pairing QR as SVG markup.',
    parameters: {
      console: { type: 'boolean', description: 'Include the (large) QR SVG markup in the result.' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: false,
        properties: {
          connected: { type: 'boolean' },
          peer: { type: 'json' },
          transport: { type: 'json' },
          state: { type: 'string' },
          message: { type: 'string' },
          phone: { type: 'json' },
          pairing: { type: 'json' },
          auto: { type: 'boolean' },
          agents: { type: 'json' },
          adb: { type: 'json' },
          server: { type: 'json' },
        },
      },
      render: (_args, value) => {
        const lines = [
          'light: ' + value.state + (value.message ? ' — ' + value.message : ''),
          'phone: ' + (value.connected ? String(value.transport ?? '') + ' (' + String(value.phone?.name || value.peer || '') + ')' : 'not connected'),
          'auto: ' + (value.auto ? 'on' : 'off') + ', running agents: ' + String(value.agents?.running ?? 0),
          'pairing: ' + String(value.pairing?.url ?? ''),
          'usb: ' + String(value.adb?.reason ?? 'unknown'),
        ]
        if (value.pairing?.qrSvg) lines.push('', String(value.pairing.qrSvg))
        return [{ type: 'text', text: lines.join('\n') }]
      },
    },
    execute(args) {
      const snapshot = lamp.snapshot({ matrix: false })
      if (args.console === true) {
        try {
          snapshot.pairing.qrSvg = qrSvg(snapshot.pairing.url, { scale: 8 }).svg
        } catch (error) {
          log.warn('cannot render the pairing QR: ' + (error?.message ?? error))
        }
      }
      return {
        connected: snapshot.connected,
        peer: snapshot.peer,
        transport: snapshot.transport,
        state: snapshot.state,
        message: snapshot.message,
        phone: snapshot.phone,
        pairing: snapshot.pairing,
        auto: snapshot.auto,
        agents: snapshot.agents,
        adb: snapshot.adb,
        server: snapshot.server,
      }
    },
  }))

  log.info('lamp ready; pairing token persisted, adb bootstrap pending')
  void lamp.setupUsb().catch((error) => log.warn('adb bootstrap failed: ' + (error?.message ?? error)))
}
