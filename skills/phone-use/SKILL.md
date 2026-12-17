---
name: phone-use
description: Control the user's Android phone (see the screen, tap, swipe, type, open apps) via the `phone-use` CLI. Use when asked to do anything on their phone.
---

# Phone Use

You control a real Android phone with the `phone-use` command. Loop: look → act → look.

## Look
- `phone-use screenshot` — saves a JPEG and prints its path. **Read that image file** to see the screen.
- `phone-use ui` — text list of visible elements with center coordinates `@(x,y)` and flags. Cheaper than a screenshot; use it to find tap targets.

All coordinates are pixels in the screenshot image (the same space `ui` reports).

## Act
- `phone-use tap X Y` · `phone-use tap-text "Send"` (tap by visible text/description) · `phone-use long-press X Y` · `phone-use double-tap X Y`
- `phone-use swipe X1 Y1 X2 Y2 [MS]` · `phone-use scroll down|up|left|right [0.1-0.9]`
- `phone-use type "text" [--clear] [--submit]` — types into the focused field (tap it first)
- `phone-use key back|home|recents|enter|backspace|notifications|quick_settings`
- `phone-use open "App name"` · `phone-use apps` · `phone-use url https://…` · `phone-use wait 1500`

Add `--shot` to any action to save a screenshot afterwards (prints the path).

## Tips
- After each action, check the result before continuing (screenshot or `ui`).
- Prefer `tap-text` / `ui` coordinates over guessing from pixels.
- Ask the user before purchases, sending messages, or deleting anything.
