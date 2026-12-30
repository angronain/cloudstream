/**
 * Carries the messages of people who watch the same film together in CloudStream, each in their own app. It cannot read
 * them: everything is sealed by the apps with keys from the invite, which never comes here. All it sees are the random
 * number of a room, sizes, times and the addresses that connect. It writes no logs, and a room is forgotten with its end.
 *
 *   GET /v1/room/<32 hex digits>   a WebSocket. The host proves the key of this relay, guests need a room that is open.
 *                                  With OPEN_ROOMS set, a host without a key can open one too, within narrower limits.
 *   GET /j                         the page an invite leads to, which opens the app
 *
 * A guest sends and gets packets as they are. The host has one connection for all: two bytes in front of each packet
 * say which guest it is from or for, and none after them sends that guest away. The text "end" from the host ends the room.
 */

const VERSION = 1

export const LIMITS = {
  // One more than the seven guests of an app, for a connection that broke and is not gone yet
  guests: 10,
  packet: 8 * 1024,
  // At once and then for each second
  guestRate: [60, 20],
  hostRate: [300, 150],
  joinRate: [30, 0.5],
  // The host's computer can sleep or change its network for this long
  withoutHostMs: 10 * 60_000,
  ageMs: 24 * 3600_000,
}

/** For rooms that were opened without the key, so nobody uses up what is there for all in a day */
export const OPEN_LIMITS = {
  // An app needs less than one a second, with some more after a jump
  guestRate: [60, 4],
  hostRate: [300, 20],
  ageMs: 12 * 3600_000,
  // Rooms in a day, of one internet address and of all together
  ofOne: 30,
  ofAll: 500,
}

/** Why a connection ends, the apps know these */
export const CLOSE = { replaced: 4001, removed: 4003, over: 4004, tooMuch: 4008, tooLarge: 4009 }

const say = (status, text) => new Response(text + '\n', { status, headers: { 'X-Relay-Version': String(VERSION), 'Cache-Control': 'no-store' } })

/** What the host's app proves to know the relay's key with, without sending it. Good for this one room. */
export async function proofOf(key, room) {
  const bytes = new TextEncoder()
  const secret = await crypto.subtle.importKey('raw', bytes.encode(key), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
  const proof = new Uint8Array(await crypto.subtle.sign('HMAC', secret, bytes.encode('open ' + room)))
  return Array.from(proof, (byte) => byte.toString(16).padStart(2, '0')).join('')
}

/** Takes the same time wherever they differ */
function isSame(a, b) {
  if (a.length !== b.length) return false
  let difference = 0
  for (let i = 0; i < a.length; i++) difference |= a.charCodeAt(i) ^ b.charCodeAt(i)
  return difference === 0
}

/** Whoever has an IPv6 address has all that start the same */
export function networkOf(address) {
  if (!address.includes(':')) return address
  const start = address.split('::')[0].split(':').filter(Boolean)
  return [...start, '0', '0', '0', '0'].slice(0, 4).join(':')
}

export default {
  async fetch(request, env) {
    const path = new URL(request.url).pathname
    if (request.method !== 'GET') return say(405, 'Only GET')
    if (path === '/j') return page()
    if (path === '/') return say(200, 'A relay for watching together in CloudStream')
    const match = /^\/v(\d+)\/room\/([0-9a-f]{32})$/.exec(path)
    if (!match) return say(404, 'Nothing here')
    if (Number(match[1]) !== VERSION) return say(426, 'Another version')
    if ((request.headers.get('Upgrade') || '').toLowerCase() !== 'websocket') return say(400, 'Only for the app')
    const room = match[2]
    const proof = request.headers.get('X-Room-Proof')
    const isOpen = proof === null && request.headers.get('X-Room-Open') !== null
    let token = ''
    if (proof !== null || isOpen) {
      // Before anything of the room is touched, so this costs strangers a request and the relay nothing else
      const isAllowed = isOpen ? env.OPEN_ROOMS === 'yes' : env.ROOM_KEY && isSame(proof, await proofOf(env.ROOM_KEY, room))
      if (!isAllowed) return say(401, 'Not the key of this relay')
      token = request.headers.get('X-Room-Token') || ''
      if (!/^[0-9a-f]{32}$/.test(token)) return say(400, 'No token')
    }
    // Nothing else of the request is passed on, only what was checked
    const headers = { Upgrade: 'websocket', 'X-Host-Token': token }
    if (isOpen) headers['X-Open-By'] = networkOf(request.headers.get('CF-Connecting-IP') || 'unknown')
    return env.ROOMS.get(env.ROOMS.idFromName(room)).fetch(new Request('https://room/', { headers }))
  },
}

/** How many may come at once, and how many after that */
class Allowance {
  constructor([atOnce, perSecond]) {
    this.atOnce = this.left = atOnce
    this.perSecond = perSecond
    this.at = Date.now()
  }

  take() {
    const now = Date.now()
    this.left = Math.min(this.atOnce, this.left + (Math.max(0, now - this.at) / 1000) * this.perSecond)
    this.at = now
    if (this.left < 1) return false
    this.left -= 1
    return true
  }
}

/**
 * Counts the rooms that are opened without the key, there is only one of it. It keeps no addresses: only what comes out
 * when they are mixed with a number that is another one each day, and all of it is deleted when the day is over.
 */
export class Door {
  constructor(state) {
    this.state = state
  }

  async fetch(request) {
    const { storage } = this.state
    const day = Math.floor(Date.now() / 86400_000)
    if ((await storage.get('day')) !== day) {
      await storage.deleteAll()
      await storage.put({ day, all: 0, mix: crypto.randomUUID() })
      await storage.setAlarm((day + 1) * 86400_000)
    }
    const text = new TextEncoder().encode((await storage.get('mix')) + ' ' + request.headers.get('X-Open-By'))
    const who = 'by ' + Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', text)).slice(0, 12), (byte) => byte.toString(16).padStart(2, '0')).join('')
    const all = (await storage.get('all')) || 0
    const own = (await storage.get(who)) || 0
    if (all >= OPEN_LIMITS.ofAll || own >= OPEN_LIMITS.ofOne) return say(429, 'Enough rooms for today')
    await storage.put({ all: all + 1, [who]: own + 1 })
    return say(200, 'Come in')
  }

  async alarm() {
    await this.state.storage.deleteAll()
  }
}

/**
 * One room. Cloudflare takes it out of memory while nobody says anything and makes a new one for the next message, so
 * all that has to last is with the connections themselves or in the storage.
 */
export class Room {
  constructor(state, env) {
    this.state = state
    this.env = env
    this.allowances = new Map()
  }

  allows(key, rate) {
    if (!this.allowances.has(key)) this.allowances.set(key, new Allowance(rate))
    return this.allowances.get(key).take()
  }

  /** Those of a connection that ended still show up for a moment */
  open(tag) {
    return this.state.getWebSockets(tag).filter((socket) => socket.readyState === 1)
  }

  async fetch(request) {
    if (!this.allows('join', LIMITS.joinRate)) return say(503, 'Too many at once')
    const token = request.headers.get('X-Host-Token')
    const openBy = request.headers.get('X-Open-By')
    let known = await this.state.storage.get('token')
    if (token && !known && openBy) {
      const door = this.env.DOOR.get(this.env.DOOR.idFromName('door'))
      const answer = await door.fetch(new Request('https://door/', { headers: { 'X-Open-By': openBy } }))
      if (answer.status !== 200) return say(429, 'Enough rooms for today')
      // Somebody else can have been faster meanwhile
      known = await this.state.storage.get('token')
    }
    let id = 0
    if (token) {
      // Somebody else with the key of the relay cannot take over a room
      if (known && !isSame(known, token)) return say(403, 'Someone else is the host')
      if (!known) await this.state.storage.put({ token, openedAt: Date.now(), isOpen: !!openBy })
      for (const old of this.open('host')) old.close(CLOSE.replaced, 'The host is here again')
      await this.state.storage.setAlarm(((await this.state.storage.get('openedAt')) || Date.now()) + (await this.ageMs()))
    } else {
      // Nothing is written for a room that is not there, however many are asked for
      if (!known) return say(404, 'No such room')
      const taken = new Set(this.open('guest').map((socket) => socket.deserializeAttachment()?.id))
      if (taken.size >= LIMITS.guests) return say(409, 'The room is full')
      // Never one that was used a moment ago, the host would take the new one for who was there before
      const last = this.state.getWebSockets('guest').reduce((most, socket) => Math.max(most, socket.deserializeAttachment()?.id || 0), 0)
      for (id = (last % 65535) + 1; taken.has(id); id = (id % 65535) + 1);
    }
    const { 0: outside, 1: inside } = new WebSocketPair()
    this.state.acceptWebSocket(inside, [token ? 'host' : 'guest'])
    inside.serializeAttachment({ id, isOpen: !!(await this.state.storage.get('isOpen')) })
    return new Response(null, { status: 101, webSocket: outside })
  }

  async webSocketMessage(socket, message) {
    const { id, isOpen } = socket.deserializeAttachment()
    const isHost = id === 0
    const { hostRate, guestRate } = isOpen ? OPEN_LIMITS : LIMITS
    if (!this.allows(socket, isHost ? hostRate : guestRate)) return socket.close(CLOSE.tooMuch, 'Too many messages')
    if (typeof message === 'string') {
      if (isHost && message === 'end') await this.end()
      return
    }
    if (message.byteLength > LIMITS.packet + (isHost ? 2 : 0)) return socket.close(CLOSE.tooLarge, 'Too large')
    if (isHost) {
      if (message.byteLength < 2) return
      const to = new DataView(message).getUint16(0)
      const guest = this.open('guest').find((other) => other.deserializeAttachment()?.id === to)
      if (!guest) return
      if (message.byteLength === 2) guest.close(CLOSE.removed, 'Removed')
      else guest.send(message.slice(2))
    } else {
      const packet = new Uint8Array(message.byteLength + 2)
      new DataView(packet.buffer).setUint16(0, id)
      packet.set(new Uint8Array(message), 2)
      this.open('host').forEach((host) => host.send(packet.buffer))
    }
  }

  async webSocketClose(socket, code) {
    try {
      // 1005 and 1006 only tell that none was given
      socket.close(code === 1005 || code === 1006 ? 1000 : code, '')
    } catch {
      // It is closed already
    }
    await this.gone(socket)
  }

  async webSocketError(socket) {
    await this.gone(socket)
  }

  async gone(socket) {
    this.allowances.delete(socket)
    const isHost = socket.deserializeAttachment()?.id === 0
    if (!isHost || this.open('host').some((other) => other !== socket)) return
    if (await this.state.storage.get('token')) await this.state.storage.setAlarm(Date.now() + LIMITS.withoutHostMs)
  }

  async ageMs() {
    return (await this.state.storage.get('isOpen')) ? OPEN_LIMITS.ageMs : LIMITS.ageMs
  }

  /** The host did not come back, or the room is too old. An app that is still there opens it again by itself. */
  async alarm() {
    const ageMs = await this.ageMs()
    const age = Date.now() - ((await this.state.storage.get('openedAt')) || 0)
    if (this.open('host').length && age < ageMs) await this.state.storage.setAlarm(Date.now() + ageMs - age)
    else await this.end()
  }

  async end() {
    await this.state.storage.deleteAlarm()
    await this.state.storage.deleteAll()
    for (const socket of this.state.getWebSockets()) socket.close(CLOSE.over, 'The room is over')
  }
}

/**
 * Only an address that starts with https can be clicked in every messenger, so an invite leads here. What is behind the
 * # stays in the browser, it is not a part of what browsers ask for.
 */
function page() {
  const nonce = crypto.randomUUID()
  return new Response(PAGE.replaceAll('NONCE', nonce), {
    headers: {
      'Content-Type': 'text/html; charset=utf-8',
      'Content-Security-Policy': `default-src 'none'; style-src 'nonce-${nonce}'; script-src 'nonce-${nonce}'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`,
      'Referrer-Policy': 'no-referrer',
      'X-Content-Type-Options': 'nosniff',
      'X-Robots-Tag': 'noindex',
      'Cache-Control': 'no-store',
    },
  })
}

const PAGE = `<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>CloudStream</title>
<style nonce="NONCE">
:root{color-scheme:dark light}
body{margin:0;min-height:100vh;display:grid;place-items:center;font:17px/1.5 system-ui,sans-serif;background:#111318;color:#e6e6ea}
main{max-width:25rem;padding:2rem;text-align:center}
h1{font-size:1.5rem;margin:0 0 1.5rem}
a{display:inline-block;padding:.8rem 2rem;border-radius:2rem;background:#3d50fa;color:#fff;text-decoration:none;font-weight:600}
p{color:#a5a7b3}
b{display:block;margin-top:.3rem;font:600 1.6rem ui-monospace,monospace;letter-spacing:.08em;color:#e6e6ea}
[hidden]{display:none}
</style>
<main>
<h1 id="title">Watch together</h1>
<a id="open" hidden>Open CloudStream</a>
<p id="help">This invite is not complete.</p>
<p id="typed" hidden><span id="label">Or type this code there</span><b id="code"></b></p>
</main>
<script nonce="NONCE">
const words = {
  fr: ['Regarder ensemble', 'Ouvrir CloudStream', "Rien ne s'ouvre\\u00a0? Copiez l'adresse de cette page et collez-la dans CloudStream, sous Regarder ensemble.", 'Ou tapez-y ce code', "Cette invitation n'est pas complète."],
  zh: ['一起看', '打开 CloudStream', '没有打开？复制本页的地址，粘贴到 CloudStream 的“一起看”里。', '或者在那里输入这个代码', '这个邀请不完整。'],
  en: ['Watch together', 'Open CloudStream', 'Nothing opens? Copy the address of this page and paste it in CloudStream, under Watch together.', 'Or type this code there', 'This invite is not complete.'],
}
const language = words[navigator.language.slice(0, 2)] ? navigator.language.slice(0, 2) : 'en'
const [title, open, help, typed, broken] = words[language]
const element = (id) => document.getElementById(id)
document.documentElement.lang = language
element('title').textContent = title
element('help').textContent = broken
const invite = location.hash.slice(1)
if (/^[A-Za-z0-9_-]{40,1200}$/.test(invite)) {
  element('open').textContent = open
  element('open').href = 'cloudstreamtogether://join#' + invite
  element('open').hidden = false
  element('help').textContent = help
  // The first byte is the format, then the ten letters of the code
  const code = atob(invite.slice(0, 16).replace(/-/g, '+').replace(/_/g, '/')).slice(1, 11)
  if (/^[0-9A-Z]{10}$/.test(code)) {
    element('label').textContent = typed
    element('code').textContent = code.slice(0, 5) + '-' + code.slice(5)
    element('typed').hidden = false
  }
}
</script>
</html>
`
