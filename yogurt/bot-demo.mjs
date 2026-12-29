// Minimal Milky (Yogurt) client — Node.js 24+, zero npm dependencies.
// Usage:
//   node bot-demo.mjs                      # connect and print events (no replies)
//   node bot-demo.mjs --seconds=10         # same, auto-exit after 10s
//   node bot-demo.mjs --reply              # reply "pong" to "/ping" in group or private chat
// Env:
//   YOGURT_BASE=http://127.0.0.1:3000      # Milky HTTP base URL
//   YOGURT_TOKEN=                          # milky.http.accessToken, if configured

const BASE = process.env.YOGURT_BASE ?? 'http://127.0.0.1:3000'
const TOKEN = process.env.YOGURT_TOKEN ?? ''
const AUTO_REPLY = process.argv.includes('--reply')
const RUN_SECONDS = Number(
  (process.argv.find((a) => a.startsWith('--seconds=')) ?? '').split('=')[1] ?? 0,
)

async function api(method, body = {}) {
  const res = await fetch(`${BASE}/api/${method}`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(TOKEN ? { Authorization: `Bearer ${TOKEN}` } : {}),
    },
    body: JSON.stringify(body),
  })
  const json = await res.json()
  if (json.status !== 'ok') {
    throw new Error(`${method} failed: retcode=${json.retcode} message=${json.message}`)
  }
  return json.data
}

function eventUrl() {
  const url = new URL('/event', BASE)
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
  if (TOKEN) url.searchParams.set('access_token', TOKEN)
  return url
}

console.log('impl:', await api('get_impl_info'))

const ws = new WebSocket(eventUrl())
ws.addEventListener('open', () => console.log('event stream connected:', ws.url))
ws.addEventListener('error', (e) => console.error('ws error:', e?.message ?? e))
ws.addEventListener('close', (e) => console.log('ws closed:', e.code, e.reason))

ws.addEventListener('message', async (e) => {
  let event
  try {
    event = JSON.parse(e.data)
  } catch {
    console.log('[raw]', e.data)
    return
  }
  if (event.event_type !== 'message_receive') {
    console.log('[event]', event.event_type)
    return
  }

  const msg = event.data
  const text = (msg.segments ?? [])
    .filter((s) => s.type === 'text')
    .map((s) => s.data?.text ?? '')
    .join('')
  console.log(
    `[${msg.message_scene}] peer=${msg.peer_id} sender=${msg.sender_id} seq=${msg.message_seq} text=${JSON.stringify(text)}`,
  )

  if (!AUTO_REPLY) return
  if (msg.sender_id === event.self_id) return // ignore echoes of own messages
  if (text.trim() !== '/ping') return

  try {
    const message = [{ type: 'text', data: { text: 'pong' } }]
    let out
    if (msg.message_scene === 'group') {
      out = await api('send_group_message', { group_id: msg.peer_id, message })
    } else if (msg.message_scene === 'friend') {
      out = await api('send_private_message', { user_id: msg.peer_id, message })
    } else {
      return
    }
    console.log('replied:', out)
  } catch (err) {
    console.error('reply failed:', err)
  }
})

if (RUN_SECONDS > 0) {
  setTimeout(() => {
    ws.close()
    setTimeout(() => process.exit(0), 200)
  }, RUN_SECONDS * 1000)
}
