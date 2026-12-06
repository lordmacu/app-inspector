-keep class com.lordmacu.fixture.flow.** { *; }
-keep class com.lordmacu.fixture.net.** { *; }
-keep class com.lordmacu.fixture.events.** { *; }
-keep class com.lordmacu.fixture.api.** { *; }
-keep class com.lordmacu.fixture.iv.** { *; }
-keep class com.lordmacu.fixture.analisis.** { *; }
-keep class com.lordmacu.fixture.mem.** { *; }
-keep class com.lordmacu.fixture.crypto.** { *; }
-keep class com.lordmacu.fixture.firma.** { *; }
# R8 inlinaba Config/Tardia y eliminaba Sesion (escrituras sin lectura); se conservan pero con nombres ofuscados para probar el mapping.
-keep,allowobfuscation class com.lordmacu.fixture.estado.Sesion { *; }
-keep,allowobfuscation class com.lordmacu.fixture.estado.Config { *; }
-keep,allowobfuscation class com.lordmacu.fixture.estado.Tardia { *; }
# Repo: métodos que devuelven String/byte[] para `watch Clase.método@return`; se conservan ofuscados y sin inlinear.
-keep,allowobfuscation class com.lordmacu.fixture.estado.Repo { *; }
-keep,allowobfuscation class com.lordmacu.fixture.estado.RetornoScenario { *; }
# colision: uno.Firma y dos.Firma comparten nombre corto tras R8; solo dos declara mkSumStrings (nombre conservado) para `capture --declares`.
-keep,allowobfuscation class com.lordmacu.fixture.colision.** { *; }
-keepclassmembernames class com.lordmacu.fixture.colision.** { *** mkSumStrings(...); }
-dontwarn org.junit.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn javax.annotation.**

# postValue queda inlineado en su unico llamador (limite documentado): se conserva ofuscado para cubrir state.livedata.post.
-keep,allowobfuscation class androidx.lifecycle.MutableLiveData { void postValue(java.lang.Object); }

# submitList (ListAdapter) queda inlineado en quien lo llama o R8 le estrecha la firma (List -> ArrayList): se conserva ofuscado para cubrir state.list.
-keep,allowobfuscation class androidx.recyclerview.widget.ListAdapter { void submitList(java.util.List); }
