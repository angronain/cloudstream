/**
 * A stand-in for the few classes of Cloudflare that the relay uses, so it can be tried on this computer only. With
 * `node local.js` it listens on 127.0.0.1 and prints its port, the tests of the app use that. It forgets the memory of a
 * room after every message, as Cloudflare may, so nothing that has to last can be kept there by mistake.
 */
import { createHash } from 'node:crypto'
import { createServer } from 'node:http'
import worker, { Door, Room } from '../src/worker.js'

const events = (socket) => (socket.server ? socket.room : null)

/** One end of a connection, what is sent to one arrives at the other */
export class Socket {
  readyState = 1
  other = null
  onmessage = () => {}
  onclose = () => {}

  send(message) {
    if (this.readyState !== 1) throw new Error('Closed')
    const { other } = this
    queueMicrotask(() => other.arrived(message))
  }

  close(code = 1005, reason = '') {
    if (this.readyState === 3) return
    const { other } = this
    this.readyState = 3
    queueMicrotask(() => other.ended(code, reason))
  }

  serializeAttachment(value) {
    this.attachment = structuredClone(value)
  }

  deserializeAttachment() {
    return structuredClone(this.attachment ?? null)
  }

  arrived(message) {
    const room = events(this)
    if (this.readyState !== 1) return
    if (room) room.run((instance) => instance.webSocketMessage(this, message))
    else this.onmessage(message)
  }

  ended(code, reason) {
    if (this.readyState === 3) return
    // As with Cloudflare, one end closes when the other did
    this.readyState = 2
    const room = events(this)
    if (room) {
      room.run((instance) => instance.webSocketClose(this, code, reason, code !== 1006)).then(() => {
        this.readyState = 3
        room.sockets.delete(this)
      })
    } else {
      this.readyState = 3
      this.onclose(code, reason)
    }
  }
}

export function installCloudflare() {
  globalThis.WebSocketPair = class {
    constructor() {
      this[0] = new Socket()
      this[1] = new Socket()
      this[0].other = this[1]
      this[1].other = this[0]
    }
  }
  const Real = globalThis.Response
  if (Real.isStandIn) return
  // The one of Node refuses the status 101
  globalThis.Response = class extends Real {
    static isStandIn = true
    constructor(body, init = {}) {
      super(body, init.webSocket ? { ...init, status: 200 } : init)
      if (init.webSocket) {
        Object.defineProperty(this, 'status', { value: 101 })
        this.webSocket = init.webSocket
      }
    }
  }
}

class RoomState {
  sockets = new Map()
  values = new Map()
  queue = Promise.resolve()
  writes = 0
  alarmAt = null
  instance = null

  constructor(forgets, make) {
    this.forgets = forgets
    this.make = make
    const { values } = this
    this.storage = {
      get: async (key) => structuredClone(values.get(key)),
      put: async (entries) => {
        this.writes++
        Object.entries(entries).forEach(([key, value]) => values.set(key, value))
      },
      deleteAll: async () => values.clear(),
      setAlarm: async (at) => {
        this.writes++
        this.alarmAt = at
      },
      deleteAlarm: async () => {
        this.alarmAt = null
      },
    }
  }

  acceptWebSocket(socket, tags) {
    socket.server = true
    socket.room = this
    this.sockets.set(socket, tags)
  }

  getWebSockets(tag) {
    return [...this.sockets].filter(([, tags]) => !tag || tags.includes(tag)).map(([socket]) => socket)
  }

  /** One after another, like in a Durable Object */
  run(block) {
    const result = this.queue.then(() => {
      if (!this.instance || this.forgets) this.instance = this.make(this)
      return block(this.instance)
    })
    this.queue = result.catch(() => {})
    return result
  }
}

export function relay({ key = 'the key', forgets = true, isOpen = false } = {}) {
  installCloudflare()
  const rooms = new Map()
  const doors = new Map()
  const env = { ROOM_KEY: key }
  if (isOpen) env.OPEN_ROOMS = 'yes'
  const namespace = (all, make) => ({
    idFromName: (name) => name,
    get: (name) => ({
      fetch: (request) => {
        if (!all.has(name)) all.set(name, new RoomState(forgets, make))
        return all.get(name).run((instance) => instance.fetch(request))
      },
    }),
  })
  env.ROOMS = namespace(rooms, (state) => new Room(state, env))
  env.DOOR = namespace(doors, (state) => new Door(state))
  return { env, rooms, doors, fetch: (path, headers = {}) => worker.fetch(new Request('https://relay.test' + path, { headers }), env) }
}

/** Real WebSockets (RFC 6455) in front of it, only as much as an app needs */
export function serve(here, port = 0) {
  const server = createServer(async (request, response) => {
    const answer = await here.fetch(request.url, {})
    response.writeHead(answer.status, Object.fromEntries(answer.headers))
    response.end(await answer.text())
  })
  server.on('upgrade', async (request, stream) => {
    stream.on('error', () => {})
    const headers = Object.fromEntries(Object.entries(request.headers).filter(([name]) => name === 'upgrade' || name.startsWith('x-')))
    const answer = await here.fetch(request.url, headers)
    if (answer.status !== 101) {
      stream.end(`HTTP/1.1 ${answer.status} No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n`)
      return
    }
    const accept = createHash('sha1').update(request.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64')
    stream.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`)
    const socket = answer.webSocket
    const frame = (kind, data) => {
      const head = data.length < 126 ? Buffer.from([0x80 | kind, data.length]) : Buffer.from([0x80 | kind, 126, data.length >> 8, data.length & 255])
      if (!stream.destroyed) stream.write(Buffer.concat([head, data]))
    }
    socket.onmessage = (message) => (typeof message === 'string' ? frame(1, Buffer.from(message)) : frame(2, Buffer.from(message)))
    socket.onclose = (code) => {
      frame(8, Buffer.from([(code === 1005 ? 1000 : code) >> 8, (code === 1005 ? 1000 : code) & 255]))
      setTimeout(() => stream.destroy(), 200)
    }
    let rest = Buffer.alloc(0)
    stream.on('data', (data) => {
      rest = Buffer.concat([rest, data])
      while (rest.length >= 6) {
        let size = rest[1] & 127
        let at = 2
        if (size === 126) {
          if (rest.length < 8) return
          size = rest.readUInt16BE(2)
          at = 4
        } else if (size === 127) return stream.destroy()
        if (rest.length < at + 4 + size) return
        const mask = rest.subarray(at, at + 4)
        const content = Buffer.from(rest.subarray(at + 4, at + 4 + size).map((byte, i) => byte ^ mask[i & 3]))
        const kind = rest[0] & 15
        rest = rest.subarray(at + 4 + size)
        if (kind === 8) socket.close(content.length >= 2 ? content.readUInt16BE(0) : 1005)
        else if (kind === 9) frame(10, content)
        else if (socket.readyState === 1 && (kind === 1 || kind === 2)) {
          socket.send(kind === 1 ? content.toString() : content.buffer.slice(content.byteOffset, content.byteOffset + content.length))
        }
      }
    })
    stream.on('close', () => socket.close(1006))
  })
  return new Promise((resolve) => server.listen(port, '127.0.0.1', () => resolve({ server, port: server.address().port })))
}

if (process.argv[1] === new URL(import.meta.url).pathname) {
  const { port } = await serve(relay({ key: process.env.ROOM_KEY || 'the key', isOpen: process.env.OPEN_ROOMS === 'yes' }), Number(process.env.PORT || 0))
  console.log(port)
  // Ends with whoever started it
  process.stdin.on('end', () => process.exit()).resume()
}
