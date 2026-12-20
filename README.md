# Phone Use

Computer use, for your Android phone. A ~90 KB app lets any AI agent **see the screen** and **tap, swipe, type, and open apps** — no root, no ADB.

```
 Claude / Codex / opencode / Hermes ──MCP over HTTP──▶ ┌────────────────────┐
 pi / scripts ── phone-use CLI ─────────────────────▶  │ Phone Use app      │
 You, in a browser ── live view ────────────────────▶  │ (accessibility svc)│
                                                       └────────────────────┘
```

The phone itself hosts an [MCP](https://modelcontextprotocol.io) server at `http://PHONE_IP:8765/mcp`, protected by a token. Nothing runs on your computer except the agent.

## Setup (2 minutes)

1. Install the APK (`phone-use.apk` from Releases, or build: `cd android && ./gradlew assembleRelease`).
2. Open **Phone Use** → *Open accessibility settings* → enable **Phone Use**.
   - Android 13+: if it's greyed out, open *App info* → ⋮ → **Allow restricted settings**, then retry.
3. The app shows your URL and token, with copy buttons for each agent's config.

Requires Android 11+. Phone and computer must reach each other: same Wi-Fi, [Tailscale](https://tailscale.com) (works anywhere), or USB with `adb forward tcp:8765 tcp:8765` (then use `http://localhost:8765`).

## Connect your agent

Replace `PHONE_IP` and `TOKEN` with the values in the app.

**Claude Code**
```sh
claude mcp add --transport http phone http://PHONE_IP:8765/mcp --header "Authorization: Bearer TOKEN"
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

## Use it from anywhere (Cloudflare Tunnel)

A tunnel gives the phone a public `https://` URL, so cloud agents, claude.ai and the Claude mobile app can reach it from any network.

**Quick (no account, URL changes each time)** — run on the phone in [Termux](https://f-droid.org/packages/com.termux/):
```sh
pkg install cloudflared
termux-wake-lock                                 # keep it alive in the background
cloudflared tunnel --url http://localhost:8765   # prints https://xxxx.trycloudflare.com
```

**Stable URL (free Cloudflare account + your domain)** — on the phone (Termux) or any always-on machine on the same network:
```sh
cloudflared tunnel login
cloudflared tunnel create phone
cloudflared tunnel route dns phone phone.example.com
cloudflared tunnel run --url http://localhost:8765 phone   # or http://PHONE_IP:8765 from another machine
```

Then paste the https URL into the app's **Public URL** field. Every "Copy" button then uses it.

- **Claude Code / Codex / opencode / Hermes:** same configs as above, with the https URL.
- **claude.ai / Claude mobile app:** Settings → Connectors → *Add custom connector* → paste the app's **connector URL** (`https://…/mcp?token=TOKEN`). These clients can't send custom headers, so the token goes in the URL.

⚠️ Anyone with the URL **and** the token controls your phone. The token is 128-bit random, but the connector URL contains it, so treat that URL like a password, and rotate the token in the app if it leaks.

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

## How it works

One `AccessibilityService` does everything: `takeScreenshot()` (Android 11+), `dispatchGesture()` for touch, the node tree for UI and text input, and global actions for keys. It also runs a tiny dependency-free HTTP server speaking MCP Streamable HTTP (JSON responses). No AndroidX, no libraries.
