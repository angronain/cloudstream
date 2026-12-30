import assert from 'node:assert/strict'
import { test } from 'node:test'
import { CLOSE, LIMITS, OPEN_LIMITS, networkOf, proofOf } from '../src/worker.js'
import { relay, serve } from './local.js'

const ROOM = 'ab'.repeat(16)
const TOKEN = '12'.repeat(16)
const settle = () => new Promise((resolve) => setTimeout(resolve, 5))
const bytes = (...values) => new Uint8Array(values).buffer
const list = (buffer) => [...new Uint8Array(buffer)]

async function join(here, headers = {}, room = ROOM) {
  const answer = await here.fetch('/v1/room/' + room, { Upgrade: 'websocket', ...headers })
  const socket = answer.webSocket
  if (!socket) return { status: answer.status }
  const got = []
  const end = {}
  socket.onmessage = (message) => got.push(message)
  socket.onclose = (code) => (end.code = code)
  return { status: answer.status, socket, got, end }
}

const host = async (here, { key = 'the key', token = TOKEN, room = ROOM } = {}) =>
  join(here, { 'X-Room-Proof': await proofOf(key, room), 'X-Room-Token': token }, room)

test('packets go from guests to the host and back, each to who it is for', async () => {
  const here = relay()
  const alex = await host(here)
  const sam = await join(here)
  const kim = await join(here)
  assert.deepEqual([alex.status, sam.status, kim.status], [101, 101, 101])
  sam.socket.send(bytes(1, 2, 3))
  kim.socket.send(bytes(9))
  await settle()
  assert.deepEqual(alex.got.map(list), [[0, 1, 1, 2, 3], [0, 2, 9]])
  alex.socket.send(bytes(0, 2, 7, 7))
  alex.socket.send(bytes(0, 99, 7))
  await settle()
  assert.deepEqual(kim.got.map(list), [[7, 7]])
  assert.equal(sam.got.length, 0)
})

test('only the key of the relay opens a room, and only a room that is open can be joined', async () => {
  const here = relay()
  assert.equal((await join(here)).status, 404)
  assert.equal(here.rooms.get(ROOM).writes, 0, 'nothing is kept of it')
  assert.equal((await host(here, { key: 'another' })).status, 401)
  assert.equal((await join(here, { 'X-Room-Proof': await proofOf('the key', 'cd'.repeat(16)), 'X-Room-Token': TOKEN })).status, 401)
  assert.equal((await host(relay({ key: '' }))).status, 401)
  assert.equal((await host(here)).status, 101)
  assert.equal((await host(here, { token: '34'.repeat(16) })).status, 403, 'nobody takes it over')
})

test('the host comes back to the same guests', async () => {
  const here = relay()
  const before = await host(here)
  const sam = await join(here)
  before.socket.close(1006)
  await settle()
  const state = here.rooms.get(ROOM)
  assert.ok(Math.abs(state.alarmAt - Date.now() - LIMITS.withoutHostMs) < 1000)
  const after = await host(here)
  assert.ok(state.alarmAt > Date.now() + LIMITS.withoutHostMs * 2)
  sam.socket.send(bytes(5))
  await settle()
  assert.deepEqual(after.got.map(list), [[0, 1, 5]])
  // Twice at once, when the old connection is not known to be broken yet
  const third = await host(here)
  await settle()
  assert.equal(after.end.code, CLOSE.replaced)
  assert.ok(state.alarmAt > Date.now() + LIMITS.withoutHostMs * 2, 'that was not the last one')
  sam.socket.send(bytes(6))
  await settle()
  assert.deepEqual(third.got.map(list), [[0, 1, 6]])
})

test('a room ends with the host, when they stay away and when they say so', async () => {
  for (const way of ['end', 'away']) {
    const here = relay()
    const alex = await host(here)
    const sam = await join(here)
    const state = here.rooms.get(ROOM)
    if (way === 'end') alex.socket.send('end')
    else {
      alex.socket.close(1000)
      await settle()
      await state.run((room) => room.alarm())
    }
    await settle()
    assert.equal(sam.end.code, CLOSE.over)
    assert.equal(state.values.size, 0)
    assert.equal(state.alarmAt, null)
    assert.equal((await join(here)).status, 404)
  }
})

test('a room with a host outlives an early alarm', async () => {
  const here = relay()
  const alex = await host(here)
  await here.rooms.get(ROOM).run((room) => room.alarm())
  await settle()
  assert.equal(alex.end.code, undefined)
  assert.ok(here.rooms.get(ROOM).alarmAt > Date.now())
})

test('guests cannot end the room, and the host can send one away', async () => {
  const here = relay()
  const alex = await host(here)
  const sam = await join(here)
  sam.socket.send('end')
  await settle()
  assert.equal(alex.end.code, undefined)
  alex.socket.send(bytes(0, 1))
  await settle()
  assert.equal(sam.end.code, CLOSE.removed)
})

test('there are limits on guests, sizes and rates', async () => {
  const here = relay({ forgets: false })
  const alex = await host(here)
  const guests = []
  for (let i = 0; i < LIMITS.guests; i++) guests.push(await join(here))
  assert.equal((await join(here)).status, 409)
  guests[0].socket.send(new ArrayBuffer(LIMITS.packet + 1))
  await settle()
  assert.equal(guests[0].end.code, CLOSE.tooLarge)
  for (let i = 0; i < LIMITS.guestRate[0] + 20; i++) if (guests[1].socket.readyState === 1) guests[1].socket.send(bytes(1))
  await settle()
  assert.equal(guests[1].end.code, CLOSE.tooMuch)
  assert.ok(alex.got.length <= LIMITS.guestRate[0] + 2)
  let last
  for (let i = 0; i < 40; i++) last = await join(here)
  assert.equal(last.status, 503)
})

test('a number is not given again right away', async () => {
  const here = relay()
  const alex = await host(here)
  await join(here)
  const sam = await join(here)
  sam.socket.send(bytes(1))
  await settle()
  const kim = await join(here)
  kim.socket.send(bytes(2))
  await settle()
  assert.deepEqual(alex.got.map(list), [[0, 2, 1], [0, 3, 2]])
})

const roomOf = (number) => number.toString(16).padStart(32, '0')
const openHost = (here, { token = TOKEN, room = ROOM, from = '203.0.113.7' } = {}) =>
  join(here, { 'X-Room-Open': '1', 'X-Room-Token': token, 'CF-Connecting-IP': from }, room)

test('without the key a room is only opened where the relay is for everybody', async () => {
  assert.equal((await openHost(relay())).status, 401)
  const here = relay({ isOpen: true })
  const alex = await openHost(here)
  assert.equal(alex.status, 101)
  assert.equal((await openHost(here, { token: '34'.repeat(16) })).status, 403, 'nobody takes it over')
  assert.equal((await openHost(here, { token: 'short', room: roomOf(1) })).status, 400)
  const sam = await join(here)
  sam.socket.send(bytes(5))
  await settle()
  assert.deepEqual(alex.got.map(list), [[0, 1, 5]])
  assert.ok(here.rooms.get(ROOM).alarmAt <= Date.now() + OPEN_LIMITS.ageMs)
  assert.equal((await host(here, { key: 'another', room: roomOf(2) })).status, 401)
  assert.equal((await host(here, { room: roomOf(3) })).status, 101, 'the key still counts')
})

test('one address opens only so many rooms in a day, and all together too', async () => {
  const here = relay({ isOpen: true })
  for (let i = 0; i < OPEN_LIMITS.ofOne; i++) assert.equal((await openHost(here, { room: roomOf(i) })).status, 101)
  assert.equal((await openHost(here, { room: roomOf(1000) })).status, 429)
  assert.equal(here.rooms.get(roomOf(1000)).writes, 0, 'nothing is kept of it')
  assert.equal((await openHost(here, { room: roomOf(3) })).status, 101, 'coming back to a room is not another one')
  assert.equal((await openHost(here, { room: roomOf(1000), from: '203.0.113.8' })).status, 101)
  assert.equal((await host(here, { room: roomOf(1001) })).status, 101, 'who has the key is not counted')
  const door = here.doors.get('door')
  assert.equal(door.values.get('all'), OPEN_LIMITS.ofOne + 1)
  assert.ok(![...door.values.keys(), ...door.values.values()].join().includes('203.0.113'), 'no address is kept')
  door.values.set('all', OPEN_LIMITS.ofAll)
  assert.equal((await openHost(here, { room: roomOf(1002), from: '203.0.113.9' })).status, 429)
  // The next day
  door.values.set('day', 1)
  assert.equal((await openHost(here, { room: roomOf(1002) })).status, 101)
  assert.equal(door.values.size, 4)
  await door.run((instance) => instance.alarm())
  assert.equal(door.values.size, 0)
})

test('a room without the key has less to say', async () => {
  const here = relay({ isOpen: true, forgets: false })
  const alex = await openHost(here)
  const sam = await join(here)
  const before = Date.now
  let ahead = 0
  Date.now = () => before() + ahead
  try {
    for (let i = 0; i < 200 && sam.end.code === undefined; i++) {
      ahead += 125
      sam.socket.send(bytes(1))
      await settle()
    }
  } finally {
    Date.now = before
  }
  assert.equal(sam.end.code, CLOSE.tooMuch, 'eight a second are too many')
  assert.equal(alex.end.code, undefined)
})

test('an IPv6 address stands for its network', () => {
  assert.equal(networkOf('203.0.113.7'), '203.0.113.7')
  assert.equal(networkOf('2001:db8:1:2:3:4:5:6'), networkOf('2001:db8:1:2::9'))
  assert.notEqual(networkOf('2001:db8:1:2::9'), networkOf('2001:db8:1:3::9'))
  assert.equal(networkOf('2001:db8::1'), '2001:db8:0:0')
})

test('everything else is refused', async () => {
  const here = relay()
  assert.equal((await here.fetch('/v2/room/' + ROOM, { Upgrade: 'websocket' })).status, 426)
  assert.equal((await here.fetch('/v1/room/' + ROOM)).status, 400)
  assert.equal((await here.fetch('/v1/room/short', { Upgrade: 'websocket' })).status, 404)
  assert.equal((await here.fetch('/other')).status, 404)
  assert.equal((await here.fetch('/')).headers.get('X-Relay-Version'), '1')
})

test('the page of an invite loads nothing and is told nothing', async () => {
  const answer = await relay().fetch('/j')
  const text = await answer.text()
  const nonce = /nonce="([^"]+)"/.exec(text)[1]
  assert.ok(answer.headers.get('Content-Security-Policy').includes(`default-src 'none'; style-src 'nonce-${nonce}'`))
  assert.ok(!text.includes('NONCE') && !/src=|https?:/.test(text))
  // The script itself, with a page that has only what it asks for
  const elements = {}
  const document = { documentElement: {}, getElementById: (id) => (elements[id] ??= { hidden: true }) }
  const invite = Buffer.concat([Buffer.from([1]), Buffer.from('ABCDE12345'), Buffer.alloc(40, 7)]).toString('base64url')
  new Function('document', 'location', 'navigator', 'atob', /<script[^>]*>([\s\S]*)<\/script>/.exec(text)[1])(document, { hash: '#' + invite }, { language: 'fr-FR' }, atob)
  assert.equal(elements.open.href, 'cloudstreamtogether://join#' + invite)
  assert.equal(elements.code.textContent, 'ABCDE-12345')
  assert.equal(elements.title.textContent, 'Regarder ensemble')
})

test('real connections on this computer', async () => {
  const { server, port } = await serve(relay())
  const open = (headers) =>
    new Promise((resolve, reject) => {
      const socket = new WebSocket(`ws://127.0.0.1:${port}/v1/room/${ROOM}`, { headers })
      socket.binaryType = 'arraybuffer'
      socket.onopen = () => resolve(socket)
      socket.onerror = reject
    })
  const alex = await open({ 'X-Room-Proof': await proofOf('the key', ROOM), 'X-Room-Token': TOKEN })
  const sam = await open({})
  const arrived = new Promise((resolve) => (alex.onmessage = (event) => resolve(list(event.data))))
  sam.send(new Uint8Array(300).fill(4))
  assert.deepEqual((await arrived).slice(0, 4), [0, 1, 4, 4])
  const closed = new Promise((resolve) => (sam.onclose = (event) => resolve(event.code)))
  alex.send('end')
  assert.equal(await closed, CLOSE.over)
  alex.close()
  server.closeAllConnections()
  server.close()
})
