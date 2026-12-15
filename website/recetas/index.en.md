# Recipes

The recipes are how-tos in the form of a blog post: each one solves a concrete problem step by step, with the question you'd ask Claude, the inspector tool that gets called under the hood and what to look for in the response. They're meant to teach you how to use App Inspector and the dynamic-analysis techniques behind it.

All of them use the **repo's test app** (`com.lordmacu.fixture`), so anyone can reproduce them exactly as written. And each one ends with **"The technique (in general)"**: the reusable concept, so you can apply it to your own app, even if it's release and obfuscated.

| Recipe | Level | What it teaches |
|---|---|---|
| [First look](primer-vistazo.md) | Basic | See what an app does right at startup (trace). |
| [Capture network](capturar-red.md) | Basic | Capture and read an app's network traffic. |
| [Trace a value](rastrear-un-valor.md) | Intermediate | Find out where a value you see on screen came from. |
| [Follow the breadcrumbs: from the tap to the request](migas-de-pan.md) | Intermediate | Follow the chain from a tap on screen to the network request. |
| [Obfuscated class](clase-ofuscada.md) | Intermediate | Find an obfuscated class by its shape. |
| [Watch a value](vigilar-un-valor.md) | Intermediate | Watch a field live and see who changes it. |
| [Fake a response](falsear-respuesta.md) | Intermediate | Change a return value and fake a network response. |
| [Pause in a method: breakpoints and local variables](breakpoints.md) | Intermediate | Pause the app in a method and read its arguments and local variables. |
| [Find a key or a word in memory](buscar-en-memoria.md) | Intermediate | Search for a key or a word in the process memory. |
| [Read this, arguments, return value and stack of a method](capturas-de-metodo.md) | Intermediate | Copy `this`/args/return value and the call tree of a method on every invocation. |
| [Recover an HMAC key](recuperar-clave-hmac.md) | Advanced | Recover an HMAC key / rebuild a signature. |
| [Crypto in memory](cripto-en-memoria.md) | Advanced | Locate cryptography in native memory. |
| [Capture native TLS (system Cronet/BoringSSL)](captura-tls-nativo.md) | Advanced | Capture TLS traffic that doesn't go through okhttp or conscrypt. |
| [When the network goes through Go (gomobile)](red-por-go.md) | Advanced | What to do when the app's network runs in a Go runtime. |
| [Freeze a process on the first hit (freeze-on-hit)](congelar-proceso.md) | Advanced | Freeze the process on the first hit to inspect it at leisure. |
| [Get into an app with anti-tamper (late-attach)](anti-tamper-late.md) | Advanced | Get in without hanging the app: attach on the fly vs restart, and let it settle. |
| [Hook without touching `.text`](sin-tocar-text.md) | Advanced | Keep an anti-tamper from detecting the hook: hardware instead of inline. |
| [Use the app as a signing oracle](oraculo-de-firma.md) | Advanced | heap + call: ask the app itself to sign or compute, without reversing the algorithm. |
| [Pull the decrypted dex from memory](dex-de-memoria.md) | Advanced | Dump the dex decrypted at runtime when the APK is packed/encrypted. |
| [Dump one live class (structure and bytecode)](volcar-clase.md) | Advanced | Download ONE class by name: dex (emulator) or readable listing via GetBytecodes (works on physical). |
| [From a .dex to readable smali/Java](decompilar-dex.md) | Intermediate | Run baksmali (resolved smali) or jadx (Java) on a dumped .dex; baksmali ships bundled in the APK. |
| [Who reads this value?](quien-lee-un-valor.md) | Advanced | Hardware watchpoint that reveals who reads or writes a constant in memory. |

## Intended use

App Inspector is a tool for **dynamic analysis and debugging**. These recipes illustrate the workflow of inspecting runtime behavior, for the purposes of technical research and integration development. Use them on your own devices with legitimately installed apps.
