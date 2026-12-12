# Screen and interaction: views, screenshots, taps and text

These tools let you see what the app displays and, with permission, drive it. Observing (`inspector_screen`, `inspector_ui_tree`, `inspector_screenshot`) needs no special permissions. Acting (`inspector_tap`, `inspector_swipe`, `inspector_input`) requires *Allow intervene* («Permitir intervenir» in the app) on that app and does not exist with `--read-only`. They depend on the Inspector's accessibility service and on the app being on screen.

Typical flow:

1. `inspector_screen` to find out which screen you are on.
2. `inspector_ui_tree` to get the nodes (`id`, `viewId`, `text`, `bounds`, `clickable`).
3. `inspector_tap` / `inspector_swipe` / `inspector_input` on a node by `view` or `id`.
4. `inspector_ui_tree` or `inspector_screenshot` to check the result.

!!! tip "Chaining ui_tree and tap"
    Tap by `view` (the tree's `viewId`) or by `id` (the node id), not by coordinates: it is more reliable. The `id` is only valid for the tree you just requested; `inspector_tap` takes a fresh tree, so if the screen changed the same `id` may be a different node. Prefer `view` if the node has one and check the node that is returned.

## `inspector_screen` — Current screen

What it is for: finding out which screen or activity the app is on right now, with the recent spans and the taps.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |

### Examples

**See the current screen:**

```json
{ "pkg": "com.example.app" }
```

You get the current screen/activity, the recent spans and the taps.

### Notes and limits

- It needs the Inspector's accessibility service active and the app on screen.
- For the view's nodes use `inspector_ui_tree`.

## `inspector_ui_tree` — View tree

What it is for: getting the app's accessible view tree, with the screen size, to decide what to tap or to read which text is displayed.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `maxNodes` | integer 1–5000 | no | no limit of its own (whatever fits in ~24 KB) | Lowers the maximum number of nodes returned. | `"maxNodes": 50` |

### Examples

**Full tree (whatever fits):**

```json
{ "pkg": "com.example.app" }
```

Each node carries `cls`, `viewId`, `text`, `bounds`, `clickable` and its id; the response includes `screenW` and `screenH`.

**Only the first 50 nodes:**

```json
{ "pkg": "com.example.app", "maxNodes": 50 }
```

### Notes and limits

- Nodes come in tree order, shallowest first. If they do not fit in ~24 KB the output is trimmed and `truncated:true` appears.
- The `bounds` and `screenW`/`screenH` are useful for `inspector_tap` and `inspector_swipe`.

## `inspector_screenshot` — Screenshot (PNG)

What it is for: saving a PNG screenshot of the app on screen as a file on your PC.

| | |
|---|---|
| **Permission** | None |
| **In `--read-only`** | Available |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `path` | string (1–500) | no | a temporary file | Path relative to the current directory where to save the PNG. It does not overwrite existing files. | `"path": "pantalla.png"` |
| `base64` | boolean | no | `false` | Additionally includes the PNG as base64 in the response. | `"base64": true` |

### Examples

**Save a screenshot:**

```json
{ "pkg": "com.example.app", "path": "pantalla.png" }
```

Returns `{path, bytes, screenW, screenH}`.

**With base64 (small PNGs only):**

```json
{ "pkg": "com.example.app", "base64": true }
```

### Notes and limits

- It needs a recording session (for example, `inspector_launch {trace:true}`, see [primeros-pasos.md](primeros-pasos.md)): it reuses the panel's capture.
- `base64:true` only works if the PNG weighs 15360 bytes or less; if it is larger it returns an error and the file stays saved.

## `inspector_tap` — Tap a view

What it is for: tapping the center of a tree node, or long-pressing it.

| | |
|---|---|
| **Permission** | *Allow intervene* |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes: it acts on the UI |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `view` | string (1–200) | one of `view` or `id` | — | The node's `viewId`: full (`com.example.app:id/login`) or just `login`. | `"view": "btn_login"` |
| `id` | integer ≥ 0 | one of `view` or `id` | — | Node id in `inspector_ui_tree`. | `"id": 14` |
| `longPress` | boolean | no | `false` | Holds the touch for ~600 ms (context menu, drag). | `"longPress": true` |

### Examples

**Tap by viewId:**

```json
{ "pkg": "com.example.app", "view": "btn_login" }
```

Returns the tapped node `{id, viewId, cls, x, y, longPress}`. Check that it is the one you expected.

**Tap by tree id:**

```json
{ "pkg": "com.example.app", "id": 14 }
```

**Long press:**

```json
{ "pkg": "com.example.app", "view": "message_item", "longPress": true }
```

### Notes and limits

- Without *Allow intervene*, it responds `isError`: turn it on with `inspector_permission` (see [primeros-pasos.md](primeros-pasos.md)).
- If the screen changed, the same `id` may point to a different node; prefer `view`.

## `inspector_swipe` — Swipe / scroll

What it is for: swiping a finger to scroll a list or make a gesture, through accessibility.

| | |
|---|---|
| **Permission** | *Allow intervene* |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes: it acts on the UI |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `view` | string (1–200) | node mode | — | `viewId` of the node to swipe. | `"view": "recycler"` |
| `id` | integer ≥ 0 | node mode | — | Node id from `inspector_ui_tree` (alternative to `view`). | `"id": 7` |
| `dir` | `up` \| `down` \| `left` \| `right` | node mode | — | Finger direction. To go down a list, the finger goes `up`. | `"dir": "up"` |
| `frac` | number 0.05–1 | no | 0.6 | Fraction of the node the finger travels. | `"frac": 0.3` |
| `fromX` | integer ≥ 0 | coordinate mode | — | Start X in pixels. | `"fromX": 540` |
| `fromY` | integer ≥ 0 | coordinate mode | — | Start Y in pixels. | `"fromY": 1600` |
| `toX` | integer ≥ 0 | coordinate mode | — | End X in pixels. | `"toX": 540` |
| `toY` | integer ≥ 0 | coordinate mode | — | End Y in pixels. | `"toY": 600` |
| `durMs` | integer 50–5000 | no | 300 | Gesture duration in ms; slower is more controlled and has less inertia. | `"durMs": 800` |

### Actions

There are two ways to call it:

- **By node:** `view` or `id`, plus `dir` and optional `frac`.
- **By coordinates:** `fromX`, `fromY`, `toX`, `toY` (pixels; `screenW`/`screenH` come from `inspector_ui_tree`).

### Examples

**Go down a list:**

```json
{ "pkg": "com.example.app", "view": "recycler", "dir": "up" }
```

Returns `{swiped:{from, to, durMs, ...}}`.

**Short, slow scroll:**

```json
{ "pkg": "com.example.app", "id": 7, "dir": "up", "frac": 0.3, "durMs": 800 }
```

**By coordinates:**

```json
{ "pkg": "com.example.app", "fromX": 540, "fromY": 1600, "toX": 540, "toY": 600, "durMs": 400 }
```

### Notes and limits

- `dir` is the finger's direction, not the content's.
- Without *Allow intervene* it responds `isError`.

## `inspector_input` — Type text or keys

What it is for: typing text into a field and/or pressing a system key.

| | |
|---|---|
| **Permission** | *Allow intervene* |
| **In `--read-only`** | Not available |
| **Restarts or alters the app** | Yes: it acts on the UI |

### Parameters

| Parameter | Type | Required | Default | Description | Example |
|---|---|---|---|---|---|
| `pkg` | string | yes | — | App package, e.g. `com.example.app`. | `"pkg": "com.example.app"` |
| `view` | string (1–200) | no | the field with input focus | `viewId` of the field to type into. | `"view": "search_input"` |
| `text` | string (1–300 characters) | no | — | Text to put in the field. | `"text": "hola"` |
| `key` | enum | no | — | `back`, `home`, `recents`, `notifications` or `enter`. | `"key": "enter"` |

Provide `text` and/or `key`.

### Examples

**Type into a field:**

```json
{ "pkg": "com.example.app", "view": "search_input", "text": "hola" }
```

**Confirm with enter:**

```json
{ "pkg": "com.example.app", "key": "enter" }
```

**Go back:**

```json
{ "pkg": "com.example.app", "key": "back" }
```

### Notes and limits

- Without `view`, the text goes to the field that has input focus.
- To focus a field first, use `inspector_tap`.
- Without *Allow intervene* it responds `isError`.
