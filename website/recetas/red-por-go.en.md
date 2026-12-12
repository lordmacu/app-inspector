# When the network goes through Go (gomobile)

<!-- CONCEPTUAL -->

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_modules`, `inspector_heap_find`, `inspector_methods`, `inspector_call`, `inspector_native_find`</small>

Today we'll look at what to do when we open an app, check `inspector_network` and nothing shows up, even though the app is clearly talking to a server. A frequent cause: the network layer is written in Go and packaged with gomobile. That code doesn't go through OkHttp or Conscrypt, so the Java hooks don't see it.

This recipe is **conceptual**: the repo's test app doesn't use Go, so the steps run against an imaginary app, `com.example.app`, and there are no real outputs. What matters is the technique.

## What we'll use
- `inspector_modules` — to see the loaded `.so` files and recognize the Go one ([native memory](../mcp/memoria-nativa.md)).
- `inspector_heap_find` — to find the Java object that wraps the Go code ([Java heap](../mcp/heap-java.md)).
- `inspector_methods` — to list that wrapper's methods ([Java heap](../mcp/heap-java.md)).
- `inspector_call` — to use the wrapper as a signing oracle ([call and intervene](../mcp/llamar-e-intervenir.md)).
- `inspector_native_find` — to search for the plaintext in native memory ([native memory](../mcp/memoria-nativa.md)).

## Setup
- An app enabled in the Inspector, with the sample package `com.example.app`.
- For the oracle step, the *Allow call* gate («Permitir llamar» in the app): `inspector_permission {"pkg":"com.example.app","permission":"call","on":true}`.
- Launch the app with trace so there is a live session.

## Step 1 — Notice that the network isn't visible
We launch the app and use it for a while. If `inspector_network` comes back empty (or nearly so) even though the app loads data, we suspect native networking.

We ask Claude:
> "Launch com.example.app with trace and tell me whether you see network requests."

Under the hood, Claude calls:
```text
inspector_launch {"pkg":"com.example.app","trace":true}
inspector_network {"pkg":"com.example.app"}
```

With no requests, the network isn't in OkHttp/HttpURLConnection. It could be native BoringSSL, or Go.

## Step 2 — Recognize Go in the modules
We ask for the list of loaded modules and look for `libgojni.so` (or `libgojni*`, or a big `.so` like `lib*_go.so`).

We ask Claude:
> "List the modules of com.example.app and tell me if there's anything Go-related."

Under the hood, Claude calls:
```text
inspector_modules {"pkg":"com.example.app"}
```

If `libgojni.so` shows up, there is a Go runtime inside the app. The MCP also helps: when a response from `inspector_modules`, `inspector_classes`, `inspector_methods` or `inspector_heap_find` mentions `libgojni`, `libmg*.so`, `go.Seq`, `incGoObjectRef` or `refnum`, it adds a `hint` field warning that the app loads Go (gomobile) and summarizing this same recipe.

## Step 3 — Find the Java wrapper
gomobile generates Java classes that act as a bridge into Go: the base is called `go.Seq` and the app's packages usually come out named after the Go module/package (for example `demo.GoBridge`). We look for live instances of the wrapper class.

We ask Claude:
> "Search the heap for instances of the Go wrapper class, the one hanging off go.Seq."

Under the hood, Claude calls:
```text
inspector_heap_find {"pkg":"com.example.app","class":"demo.GoBridge","max":5}
```

The name `demo.GoBridge` is a made-up example: use the one you see in the `hint` or in the class list. Each instance comes with a `#n` handle.

## Step 4 — Pick the method that signs
We list the wrapper's methods and look for one that takes what the app signs (URL, body, parameters) and returns `String` or `byte[]`.

We ask Claude:
> "List the methods of that class and tell me which ones return String or byte[]."

Under the hood, Claude calls:
```text
inspector_methods {"pkg":"com.example.app","class":"demo.GoBridge"}
```

## Step 5 — Use the wrapper as an oracle
With the *Allow call* permission on, we call the method on the handle from step 3 with the same arguments we saw the app use. If it returns the correct signature, we have an oracle: we can ask it for signatures on new inputs without understanding the Go code.

We ask Claude:
> "Call that method on handle #12 with these arguments and show me the result."

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.example.app","permission":"call","on":true}
inspector_call {"pkg":"com.example.app","method":"demo.GoBridge.sign","on":"#12","args":["/api/items?page=1"]}
```

Careful: calling Go from outside can touch internal counters or the `refnum` of `go.Seq` objects. Make few calls and check that the app stays stable.

## Step 6 — The other route: native memory
If there is no useful wrapper (or you want to see the traffic, not just the signature), we go to native memory. We locate the Go `.so` with `inspector_modules` and search it for a text we know travels in the clear, such as a domain or a parameter name.

We ask Claude:
> "Search for the text "/api/items" in the memory of libgojni.so."

Under the hood, Claude calls:
```text
inspector_native_find {"pkg":"com.example.app","pattern":"/api/items","text":true,"module":"libgojni.so"}
```

The addresses it returns are candidates: from there you hook with native hooks or `memcap` (see the memory recipe and the native network manual).

```bash
inspector tool native_find '{"pkg":"com.example.app","pattern":"/api/items","text":true,"module":"libgojni.so"}'
```

## The technique (in general)
**Problem.** Java hooks (OkHttp, `HttpURLConnection`, Conscrypt) and the native TLS of the system libssl only see traffic that passes through them. A Go binary ships its own pure-Go `crypto/tls`, doesn't use BoringSSL or `SSL_read`/`SSL_write`, and talks to the kernel through its own syscalls. From Java you only see a thin bridge: gomobile packs everything into `libgojni.so` and exposes a few `go.Seq` classes and the wrappers for each Go module.

**How to recognize it in any app.** (1) The network "doesn't exist" for `inspector_network` even though the app works; (2) `inspector_modules` shows `libgojni.so` or another big Go `.so`; (3) when you hook an address in it, the name comes out as a Go function (`crypto/tls.(*Conn).Read`, `main.*`), because the inspector reads them from `.gopclntab` even if the binary is stripped; (4) the MCP adds the gomobile `hint`.

**Two routes.**
1. **Java wrapper as an oracle** (the cheapest): if what you want is a signature or a computed value, you don't need to decrypt Go. Find the wrapper with `inspector_heap_find`, the method with `inspector_methods` and call it with `inspector_call` (requires *Allow call*). It's a black box that answers your inputs.
2. **Native memory**: for the plaintext traffic, `inspector_native_find` locates constants or texts in the `.so`, and `memcap` captures the plaintext if the runtime moves it with `memcpy`/`memmove`. Hook by Go function name only if the above isn't enough; Go doesn't use the C ABI, so `--hw` and `--stack` are advisable to find the buffer.

Honestly: there is no one-button "capture Go TLS" like the one for BoringSSL. That's why you start with the oracle if it's enough, and with memcap if you need the stream.

## What we learned
- Empty `inspector_network` with the app working = network outside Java.
- `libgojni.so`, `go.Seq`, the Go module wrappers and the MCP `hint` give gomobile away.
- A Java wrapper is a door: with `inspector_call` it becomes a signing oracle.
- For the traffic plaintext, native memory (`inspector_native_find`, `memcap`).

## Tips
- Read the `hint` in module, class and method responses: it already summarizes the recipe.
- Try the oracle first; it's the cheapest and doesn't require understanding Go.
- Use the same arguments you saw the app use; if you don't know them, capture them first with Java hooks on the wrapper.
- Narrow `inspector_native_find` with `module` to keep it fast.
- Few calls into Go: they can touch counters or `refnum`.
- If the handle disappears, repeat `inspector_heap_find`: the GC may have collected it (`pin` in `inspector_call` pins the returned object).

## Common errors
- `inspector_call` answers with a permission error → *Allow call* is off → `inspector_permission {"pkg":"com.example.app","permission":"call","on":true}`.
- The `hint` says the wrapper can't be called → read-only session → use the native memory route.
- `inspector_heap_find` finds no instances → the wrapper hasn't been created yet → use the app until it fires the network and repeat.
- `inspector_native_find` doesn't find the text → it travels encrypted or fragmented → look for another constant or use `memcap`.

## Next step
- [Capture the network](capturar-red.md) for the case where it does go through Java or BoringSSL.
- [Crypto in memory](cripto-en-memoria.md) to locate the signature by patterns.
- Reference: [native memory](../mcp/memoria-nativa.md) and [call and intervene](../mcp/llamar-e-intervenir.md).
