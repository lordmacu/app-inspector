# Using the app as a signing oracle (heap + call)

<small>Level: Advanced · ⏱ ~15 min · Tools: `inspector_heap_find`, `inspector_call`, `inspector_pin`, `inspector_permission`</small>

Today we'll solve an awkward problem: an app signs its requests (an `X-Sign`, for example) with an obfuscated algorithm, or one buried in a `.so` or in Go code, and reproducing it outside the app would cost days of reverse engineering. The lazy and effective alternative is **not to reverse it**: we find the object that signs, already alive in memory, and ask the app itself to sign whatever we want.

On the test app we'll use the `Firmada` class, whose `firmar(dato)` method returns `dato + campo`. The algorithm is trivial on purpose; what matters is the flow, identical for a real one.

## What we'll use
- `inspector_heap_find` — finds live instances of a class and returns their handles ([reference](../mcp/heap-java.md)).
- `inspector_call` — runs an app method on that handle and returns the result ([reference](../mcp/llamar-e-intervenir.md)).
- `inspector_pin` — pins the handle so the GC doesn't collect it between calls.
- `inspector_permission` — to turn on *Allow call* («Permitir llamar» in the app) ([reference](../mcp/primeros-pasos.md)).

## Setup
- Test app (`com.lordmacu.fixture`) installed and enabled in the Inspector.
- `inspector_call` **runs app code**, so it requires *Allow call*. `inspector_heap_find` is read-only and doesn't ask for it.
- The `estado-retorno` scenario loads `Firmada` and uses it once (`fm.campo = "c"`, `firmar("d")`). It's triggered with:

```bash
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-retorno
```

Note: that scenario doesn't retain the instance, so the GC may have already collected it. That's why step 5 shows the `onNew` alternative.

## Step 1 — Turn on *Allow call*
Without the permission, `inspector_call` responds `isError`. We turn it on from the PC, with no confirmation on the phone.

We ask Claude:
> "Allow calling methods in the test app."

Under the hood, Claude calls:
```text
inspector_permission {"pkg":"com.lordmacu.fixture","permission":"call","on":true}
```

Response (trimmed):
```json
{"relaunch": true}
```
If it comes with `relaunch:true`, the app needs to be relaunched to have the permission (an app opened earlier responds "Relanza la app"); if you already opened it with the permission on, you can carry on.

## Step 2 — Launch the scenario
We trigger `estado-retorno` with the `am start` above. This loads the `Firmada` class in the app; until then, `heap_find` has nothing to find.

## Step 3 — Find the live instance
We ask Claude:
> "Find live instances of `com.lordmacu.fixture.api.Firmada`."

Under the hood, Claude calls:
```text
inspector_heap_find {"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.api.Firmada"}
```

Response (trimmed):
```json
{
  "sessionId": 100,
  "class": "com.lordmacu.fixture.api.Firmada",
  "total": 1,
  "truncated": false,
  "objects": [
    {"handle": 1, "class": "com.lordmacu.fixture.api.Firmada", "hash": 66529380, "hashHex": "3f72864", "size": 12,
     "fields": [{"name": "campo", "type": "java.lang.String", "value": "c"}]}
  ]
}
```
Each instance comes with a handle (`#n`). Note the number: we use it as `on` in the call. If the list comes back empty, go to step 5.

## Step 4 — Ask the app to sign
We call `firmar` on that handle with an argument of our own. Here we replace `#1` with the real handle from the previous step.

We ask Claude:
> "Call `firmar("hola")` on instance #1."

Under the hood, Claude calls:
```text
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"on":"#1"}
```

Response (trimmed):
```json
{"status": "ok", "value": "holac", "handle": null, "exception": null, "ms": 114.9}
```
Look at `status` and `value`. For an instance with `campo = "c"` we expect `holac`; with an empty `campo`, `hola`. That string was computed by **the app's real code**, not by a reimplementation of ours.

```bash
inspector tool call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"on":"#1"}'
```

## Step 5 — No live instance: `onNew`
If `heap_find` returned nothing (GC, or the app hasn't created it yet), we ask the inspector to create a temporary instance with the no-argument constructor. It works for stateless signers; if the signer needs configuration (an injected key, a context), the new instance won't have it and you should use the live one.

```text
inspector_call {"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"onNew":true}
```

Response (trimmed):
```json
{"status": "ok", "value": "hola", "handle": null, "exception": null, "ms": 88.7}
```
Here `campo` is empty, so `value` is `hola`.

## Step 6 — Pin the handle to call many times
If you're going to sign several inputs, the handle can die with a GC ("ya no existe (GC)"). We pin it.

```text
inspector_pin {"pkg":"com.lordmacu.fixture","action":"pin","ref":"#1"}
```

Response (trimmed):
```json
{"sessionId": 100, "pinned": true, "handle": 1, "count": 1}
```
Now repeat step 4 with other arguments. When you're done, `inspector_pin {"pkg":"com.lordmacu.fixture","action":"unpin","ref":"all"}` releases everything.

## What we learned
- A live instance of the signing class is worth more than understanding its algorithm: `heap_find` locates it and `call` runs it.
- The result is **byte-exact** with what the app would send, because the app itself computes it.
- `onNew` is plan B for stateless signers; `pin` keeps the handle alive between calls.
- Everything requires *Allow call*; without it, `isError`.

## The technique (in general)
**Problem.** You want to produce valid signatures (a header, a token, a hash with a secret salt) but the algorithm is obfuscated, lives in native code or Go, or depends on a secret you don't know the location of.

**When to apply it.** Suspect this path when:
- the signed value doesn't show up in the Java crypto (the `crypto` preset doesn't show an HMAC/SHA of the message), or
- the trace shows the value comes out of a method that delegates to JNI or to a Go object, or
- you don't need to sign *off* the device, only to be able to sign arbitrary inputs while you have the phone at hand.

**How.** First locate the class that signs (with the trace, `inspector_capture` with `ret:true`/`stack`, or `inspector_classes` by shape; see [Obfuscated class](clase-ofuscada.md)). Then `inspector_heap_find` gives you the live instance and `inspector_call` uses it as an **oracle**: your input, the app's output. Compare it once with a known real request; if it matches, the oracle is validated.

**When it's enough and when it isn't.** The live oracle is enough if you can keep the device connected and the app alive (automation, testing, a service that signs on demand). It doesn't work if you need to sign **without a device**: there you have to reproduce the crypto outside, and the oracle becomes your verifier (compare your implementation against it). To recover the key and the algorithm, see [Recover an HMAC key](recuperar-clave-hmac.md). Practical limitations: the method runs on the app's thread (`onMain` if it requires it), and with the app in the background or frozen it can hang.

## The oracle as a service: HTTP endpoint and verifier
If you're going to sign from a script (a Python PoC that reproduces the protocol, say), you don't need to reimplement the crypto: ask the oracle for the signatures over HTTP. `inspector_panel` starts a server on `127.0.0.1` that exposes every MCP tool at `POST /api/tool/<tool>`; `inspector_call` is thus a sign-on-demand service.

Ask Claude:
> "Open the panel."

It returns the URL (`http://127.0.0.1:<port>`). From your script, POST to `inspector_call` with two required headers —`Host` and `x-inspector: 1`, the panel's guard rejects anything else— and the same body as the tool:

```python
import requests
PORT = 8731  # the one inspector_panel gave
r = requests.post(f"http://127.0.0.1:{PORT}/api/tool/inspector_call",
    headers={"Host": f"127.0.0.1:{PORT}", "x-inspector": "1"},
    json={"pkg": "com.example", "method": "com.example.Signer.sign",
          "args": ["what-I-want-to-sign"], "on": "#1"})
print(r.json()["value"])   # the signature, computed by the app
```
The panel must be open and *Allow call* turned on; the endpoint only listens on `127.0.0.1`.

**As a verifier.** Once you've reproduced the crypto off-device, the oracle becomes your regression test: for each input, compare byte for byte what your implementation returns against what the endpoint answers. If they all match, your repro is correct; the first `mismatch` tells you exactly which input breaks it. (For standard HMAC/digest signatures, `inspector_capture ops` already recomputes and marks `recomputed: match|mismatch` without you supplying the formula.)

## Finding the signer and its inputs
Before calling the oracle you need to know **which** method signs and **with what**. Two steps, both read-only:

- **Who signs.** Capture a real request (network), copy the signature bytes (the `X-Sign`) and pass them to `inspector_find_value {text:"<signature>", where:"all"}`: it tells you in which method, capture or trace that value appeared — i.e. who produced it. `inspector_capture diff`/`ops` also test hash/HMAC hypotheses over that method's arguments.
- **With what.** `inspector_capture {method, stack:true}` shows the callers, and `inspector_state watch` on the fields the method reads reveals its inputs (key, clock, nonce). That tells you whether `onNew` will work (stateless signer) or whether you need the live instance, and what data a device-less repro would have to supply.

## Tips
- Validate the oracle against a captured real signature before trusting it.
- If there are several instances, try each handle; compare `fields` with `inspector_object` to pick the configured one.
- If the method has overloads, the error lists the candidates: pass `sig` (JNI signature) to choose.
- Binary arguments: `{"hex":"…"}` or `{"bytes":"<base64>"}` in `args`.
- Adjust `timeoutSeconds` if the signer is slow.
- Finish with `inspector_undo_all` and turn off *Allow call* if you no longer need it.

## Common errors
- `isError` on `inspector_call` → *Allow call* is missing → step 1.
- Empty `heap_find` → the class isn't loaded or the instance no longer exists → launch the scenario or use `onNew`.
- "ya no existe (GC)" → handle not pinned → `inspector_pin`.
- Value different from the real one with `onNew` → the new instance lacks the live one's state (key/field) → use `heap_find`.
- Hangs with the app in the background → the thread is paused → bring it to the foreground.

## Next step
- [Recover an HMAC key and rebuild a signature](recuperar-clave-hmac.md) to reproduce the signature without a device.
- References: [Java heap](../mcp/heap-java.md) and [calling methods and intervening](../mcp/llamar-e-intervenir.md).

<!-- VERIFICAR:
adb shell am start -f 0x20000000 -n com.lordmacu.fixture/.MainActivity --es scenario estado-retorno
inspector tool permission '{"pkg":"com.lordmacu.fixture","permission":"call","on":true}'
inspector tool heap_find '{"pkg":"com.lordmacu.fixture","class":"com.lordmacu.fixture.api.Firmada"}'
inspector tool call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"on":"#1"}'
inspector tool call '{"pkg":"com.lordmacu.fixture","method":"com.lordmacu.fixture.api.Firmada.firmar","args":["hola"],"onNew":true}'
inspector tool pin '{"pkg":"com.lordmacu.fixture","action":"pin","ref":"#1"}'
inspector tool pin '{"pkg":"com.lordmacu.fixture","action":"unpin","ref":"all"}'
-->
