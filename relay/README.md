# A relay for watching together

CloudStream can keep the films of several people in step while each of them plays from their own source. At home the apps
talk to each other directly. For friends in other places they need something in between that both can reach: this small
program on a free Cloudflare account. CloudStream has one built in, so nobody has to set anything up. This is for whoever
wants a relay of their own.

It is one file, `src/worker.js`, without any dependencies.

## Putting it online

You need a free account at [cloudflare.com](https://dash.cloudflare.com/sign-up) (no card, no domain) and
[Node](https://nodejs.org).

On a Mac or Linux, `./setup.sh` in this folder does all of it: it opens the browser to sign in, puts the relay online, makes
a key and copies the address for CloudStream, to paste under Settings, Watching together. It keeps a sign-in of its own, so
another Cloudflare account you use with wrangler is left alone. By hand it goes like this:

1. Open a terminal in this folder.
2. `npx wrangler login` opens the browser, where you allow it to use your account.
3. `npx wrangler deploy` puts the relay online and prints its address, like `https://together.yourname.workers.dev`.
   The first time it asks you to choose the name in the middle.
4. Make a key, for example with `openssl rand -hex 20`, and keep it for the next two steps.
5. `npx wrangler secret put ROOM_KEY` asks for the key. Until this is done, the relay opens no room for anybody.
6. In CloudStream, under Settings, Watching together, enter the address with the key behind a `#`:
   `https://together.yourname.workers.dev/#the-key`

Friends need nothing of this. The invite you send them has the address, but not the key. Only give the key to people who
should be able to open rooms on your account. To take it back, run
`./setup.sh --new-key` or repeat step 5 with a new one.

To update the relay, run `./setup.sh` again or repeat step 3. To remove it, `npx wrangler delete`.

## For everybody or only with the key

A relay opens rooms for those who have its key. `./setup.sh --open` lets everybody open rooms without one, like the relay
that is built into the app (`--closed` ends that, by hand it is `npx wrangler deploy --var OPEN_ROOMS:yes`). Rooms without
the key have narrower limits: 30 a day from one internet address and 500 a day in all, 4 messages a second from each guest,
and half a day until they end.

## What it can see

Everything the apps say to each other is encrypted with keys that come from the code in the invite, which never reaches
the relay: in the link it is behind the `#`, a part that browsers and apps keep to themselves. The relay sees a random
number for the room, when and how much is sent, and the internet addresses that connect. It does not see titles, names or
codes. It writes no logs, and all it keeps of a room are a random token and the time it was opened, until the room ends. To
count the rooms that are opened without the key it keeps a scrambled form of the addresses that did, until the end of the day.
Cloudflare, who runs the computers, sees the same and counts how much is used.

## What it is protected against

- Rooms are only opened by an app that proves the key, unless the relay is for everybody. Someone without it can join no room but the one they have an invite
  for, and cannot use the relay for anything else.
- A room has at most 10 connections, 8 KB for each message and 20 messages a second from each guest. It ends when the
  host closes it, ten minutes after the host is gone, or after a day.
- What this cannot stop: anybody who knows the address can ask it for rooms that do not exist. The relay refuses, but every
  question counts towards what is free in a day. If somebody does that on purpose, the relay stops until the next day
  (midnight UTC). Nothing is charged on the free plan. It helps to deploy it again under another `name` in `wrangler.toml`.
- **Never put the key into an app that others can download.** Whoever has the app can read the key out of it, however it is
  hidden, and then open rooms on your account without any of the narrower limits. A relay for everybody needs no key.

## What is free

When this was written the free plan had 100,000 requests a day, where 20 messages of a WebSocket count as one request, and
13,000 GB-seconds a day for the rooms. An hour with four people takes about 300 requests and at most 450 GB-seconds, so
there is enough for at least 28 hours of watching in a day. Please check the current numbers on
[Cloudflare's page](https://developers.cloudflare.com/durable-objects/platform/pricing/).

## Trying it without Cloudflare

`npm test` runs the tests, with a stand-in for Cloudflare's classes in `test/local.js`. `node test/local.js` starts the
relay on 127.0.0.1 and prints its port, the tests of the desktop app use that.

Some things only show on the real one: that rooms sleep and wake up as they should, how long messages take over the
internet, and what is answered when the free share of a day is used up.
