# Phone Use

Computer use, for your Android phone. A ~100 KB app lets any AI agent **see the screen** and **tap, swipe, type, and open apps** — no root, no ADB.

```
 Claude / Codex / opencode / Hermes ──MCP over HTTP──▶ ┌────────────────────┐
 pi / scripts ── phone-use CLI ─────────────────────▶  │ Phone Use app      │
 You, in a browser ── live view ────────────────────▶  │ (accessibility svc)│
                                                       └────────────────────┘
```

The phone itself hosts an [MCP](https://modelcontextprotocol.io) server at `http://PHONE_IP:8765/mcp`, protected by a token. Nothing runs on your computer except the agent.

## Setup (2 minutes)

1. Install the APK (`phone-use.apk` from Releases, or build: `cd android && ./gradlew assembleRelease`).
   - Blocked by Play Protect? Install with `adb install phone-use.apk` instead.
   - Building releases from your fork? Run `scripts/setup-signing.sh` once so every APK can update the previous one.
2. Open **Phone Use** → *Open accessibility settings* → enable **Phone Use**.
   - Android 13+: if it's greyed out, open *App info* → ⋮ → **Allow restricted settings**, then retry.
3. The app shows your URL and token, with copy buttons for each agent's config.

Requires Android 11+. The agent must reach the phone: same Wi-Fi, USB with `adb forward tcp:8765 tcp:8765` (then use `http://localhost:8765`), or from anywhere with the [built-in relay](#use-it-from-anywhere-built-in-relay).

## Connect your agent

Replace `PHONE_IP` and `TOKEN` with the values in the app.

**Claude Code**
```sh
claude mcp add --scope user --transport http phone http://PHONE_IP:8765/mcp --header "Authorization: Bearer TOKEN"
```

**Codex** — `~/.codex/config.toml`
```toml
[mcp_servers.phone]
url = "http://PHONE_IP:8765/mcp"
bearer_token_env_var = "PHONE_USE_TOKEN"   # export PHONE_USE_TOKEN=TOKEN
```

**opencode** — `opencode.json`
```json
{ "mcp": { "phone": { "type": "remote", "url": "http://PHONE_IP:8765/mcp",
                      "headers": { "Authorization": "Bearer TOKEN" } } } }
```

**Hermes Agent** — `~/.hermes/config.yaml`
```yaml
mcp_servers:
  phone:
    url: "http://PHONE_IP:8765/mcp"
    headers:
      Authorization: "Bearer TOKEN"
```

**pi** (no MCP by design — uses the CLI + skill)
```sh
cp cli/phone-use ~/.local/bin/ && phone-use setup http://PHONE_IP:8765 TOKEN
cp -r skills/phone-use ~/.pi/agent/skills/
```
The same skill works for any agent that has a shell (Claude Code skills, Codex, etc.).

**Claude Desktop / any stdio-only client** — use the CLI as a bridge:
```json
{ "mcpServers": { "phone": { "command": "python3", "args": ["/path/to/phone-use", "mcp"],
  "env": { "PHONE_USE_URL": "http://PHONE_IP:8765", "PHONE_USE_TOKEN": "TOKEN" } } } }
```

## Use it from anywhere (built-in relay)

The app can dial out to a tiny **Cloudflare Worker** you own and get a public `https://` URL, with no open ports, no `cloudflared` and no Termux. It works on mobile data, behind any NAT, and from cloud agents, claude.ai and the Claude mobile app.

```
agent ──https──▶ your Worker (/p/<channel>/…) ══ one WebSocket the phone opened ══▶ Phone Use
```

**1. Deploy the relay once** (free Cloudflare account):

[![Deploy to Cloudflare](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/psnehanshu/phone-use/tree/main/relay)

or from a terminal:
```sh
cd relay && npm install && npx wrangler deploy   # prints https://phone-use-relay.<you>.workers.dev
```

**2. In the app → Remote access**, paste the Worker URL and tap *Save*. The status turns green and shows your phone's public MCP URL:
`https://phone-use-relay.<you>.workers.dev/p/<channel>/mcp`

Every "Copy" button then uses that URL.

- **Claude Code / Codex / opencode / Hermes / CLI:** same configs as above, with this URL.
- **claude.ai / Claude mobile app:** Settings → Connectors → *Add custom connector* → paste the app's **connector URL** (`…/mcp?token=TOKEN`). These clients can't send custom headers, so the token goes in the URL.

**How it stays safe**
- The phone checks its access token on every request, same as on Wi-Fi. The relay only passes bytes along.
- `<channel>` is a hash of a secret that never leaves the phone (except to your relay). Knowing the URL isn't enough to pretend to be your phone.
- Anyone with the URL **and** the token controls your phone. Treat the connector URL like a password, and rotate the token in the app if it leaks.

**How it works**

The phone side is a Kotlin `RelayListener`, a virtual listener like Go's `net.Listener`. `accept()` returns virtual connections multiplexed over one WebSocket, so the same HTTP server serves both the LAN port and the relay. The Worker is a single Durable Object per phone that pipes raw HTTP bytes. It uses WebSocket hibernation, so an idle phone costs ~nothing on the free plan.

*Prefer `cloudflared` or Tailscale?* They still work. Point them at `http://PHONE_IP:8765` and use that URL instead.

## Tools

| Tool | What it does |
|---|---|
| `screenshot` | JPEG of the screen (longest side 1280 px). All coordinates use this image's pixels. |
| `get_ui` | Visible elements from the accessibility tree: text, id, center `@(x,y)`, flags. Cheap and precise. |
| `tap`, `double_tap`, `long_press` | Touch at x,y |
| `swipe`, `scroll` | Gestures; `scroll down` reveals content below |
| `tap_text` | Tap an element by its visible text / description / id |
| `type_text` | Type into the focused field (`clear`, `submit`) |
| `press_key` | back, home, recents, enter, backspace, notifications, quick_settings, lock_screen, power_dialog |
| `open_app`, `list_apps`, `open_url` | Launch apps by name, open URLs / deep links |
| `wait`, `device_info` | |

Action tools return a fresh screenshot by default (`screenshot: false` to skip and save tokens).

## Live view

Open `http://PHONE_IP:8765/#token=TOKEN` in a browser to watch the phone live (~3 fps). Click to tap, drag to swipe — handy for testing and for watching your agent work.

## CLI

```sh
phone-use screenshot            # prints path to the saved JPEG
phone-use ui                    # element list with coordinates
phone-use tap 300 640 --shot    # act, then save a screenshot
phone-use tap-text "Settings"
phone-use type "hello" --submit
phone-use open Chrome
phone-use call scroll '{"direction":"down","amount":0.8}'
```

## Limits & security

- **Anyone who can reach the port and has the token controls your phone.** Keep it on a trusted network or Tailscale; rotate the token in the app; switch the server off when idle.
- Secure screens (banking, password fields) can't be captured — Android blocks it.
- Typing uses accessibility text-setting, so it replaces the field's text (appending is emulated). Works in nearly all apps; a few custom-drawn inputs (some games) won't accept it.
- Screenshots are rate-limited by Android to ~3/sec.

## Under the hood

One `AccessibilityService` does everything: `takeScreenshot()` (Android 11+), `dispatchGesture()` for touch, the node tree for UI and text input, and global actions for keys. It also runs a tiny dependency-free HTTP server speaking MCP Streamable HTTP (JSON responses). No AndroidX, no libraries.

Tests: `RELAY_TEST_URL=http://127.0.0.1:8787 ./gradlew testDebugUnitTest` (with `npx wrangler dev --port 8787` running in `relay/`) runs the HTTP server end-to-end through the real Worker.
