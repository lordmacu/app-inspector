# Recetas

Las recetas son how-tos en forma de entrada de blog: cada una resuelve un problema concreto paso a paso, con la pregunta que le harías a Claude, la herramienta del inspector que se llama por debajo y qué mirar en la respuesta. Sirven para aprender a usar App Inspector y las técnicas de análisis dinámico que hay detrás.

Todas usan la **app de prueba del repo** (`com.lordmacu.fixture`), para que cualquiera pueda reproducirlas tal cual. Y cada una termina con **«La técnica (en general)»**: el concepto reutilizable, para que lo apliques a tu propia app, aunque sea release y esté ofuscada.

| Receta | Nivel | Qué enseña |
|---|---|---|
| [Primer vistazo](primer-vistazo.md) | Básico | Ver qué hace una app nada más arrancar (traza). |
| [Capturar red](capturar-red.md) | Básico | Capturar y leer el tráfico de red de una app. |
| [Rastrear un valor](rastrear-un-valor.md) | Intermedio | Averiguar de dónde salió un valor que ves en pantalla. |
| [Seguir las migas de pan: del toque a la petición](migas-de-pan.md) | Intermedio | Seguir la cadena desde un toque en pantalla hasta la petición de red. |
| [Clase ofuscada](clase-ofuscada.md) | Intermedio | Encontrar una clase ofuscada por su forma. |
| [Vigilar un valor](vigilar-un-valor.md) | Intermedio | Vigilar un campo en vivo y ver quién lo cambia. |
| [Falsear una respuesta](falsear-respuesta.md) | Intermedio | Cambiar un retorno y falsear una respuesta de red. |
| [Pausar en un método: breakpoints y variables locales](breakpoints.md) | Intermedio | Pausar la app en un método y leer sus argumentos y variables locales. |
| [Buscar una clave o una palabra en memoria](buscar-en-memoria.md) | Intermedio | Buscar una clave o una palabra en la memoria del proceso. |
| [Leer this, argumentos, retorno y pila de un método](capturas-de-metodo.md) | Intermedio | Copiar `this`/args/retorno y el árbol de llamadas de un método en cada invocación. |
| [Recuperar una clave HMAC](recuperar-clave-hmac.md) | Avanzado | Recuperar una clave HMAC / reconstruir una firma. |
| [Cripto en memoria](cripto-en-memoria.md) | Avanzado | Localizar criptografía en memoria nativa. |
| [Capturar TLS nativo (Cronet/BoringSSL del sistema)](captura-tls-nativo.md) | Avanzado | Capturar tráfico TLS que no pasa por okhttp ni conscrypt. |
| [Cuando la red va por Go (gomobile)](red-por-go.md) | Avanzado | Qué hacer cuando la red de la app corre en un runtime de Go. |
| [Congelar un proceso en el primer hit (freeze-on-hit)](congelar-proceso.md) | Avanzado | Congelar el proceso en el primer acierto para inspeccionarlo con calma. |
| [Entrar a una app con anti-tamper (late-attach)](anti-tamper-late.md) | Avanzado | Entrar sin colgar la app: atachar al vuelo vs reiniciar, y dejar que se asiente. |
| [Enganchar sin tocar el `.text`](sin-tocar-text.md) | Avanzado | Evitar que un anti-tamper detecte el gancho: hardware en vez de inline. |
| [Usar la app como oráculo de firma](oraculo-de-firma.md) | Avanzado | heap + call: pedir a la propia app que firme o calcule, sin reversar el algoritmo. |
| [Sacar el dex descifrado de memoria](dex-de-memoria.md) | Avanzado | Volcar el dex descifrado en runtime cuando el APK está empacado/cifrado. |
| [Volcar una clase viva (estructura y bytecode)](volcar-clase.md) | Avanzado | Bajar UNA clase por nombre: dex (emulador) o listing legible por GetBytecodes (funciona en físico). |
| [De un .dex a smali/Java legible](decompilar-dex.md) | Intermedio | Correr baksmali (smali resuelto) o jadx (Java) sobre un .dex bajado; baksmali viene bundleado en el APK. |
| [¿Quién lee este valor?](quien-lee-un-valor.md) | Avanzado | Watchpoint de hardware que revela quién lee o escribe una constante en memoria. |

## Uso previsto

App Inspector es una herramienta de **análisis dinámico y depuración**. Estas recetas ilustran el flujo de inspección de comportamiento en tiempo de ejecución, con fines de investigación técnica y desarrollo de integraciones. Úsalas en dispositivos propios con apps instaladas legítimamente.
