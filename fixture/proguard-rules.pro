-keep class com.lordmacu.fixture.flow.** { *; }
-keep class com.lordmacu.fixture.net.** { *; }
-keep class com.lordmacu.fixture.events.** { *; }
-keep class com.lordmacu.fixture.api.** { *; }
-keep class com.lordmacu.fixture.iv.** { *; }
-keep class com.lordmacu.fixture.analisis.** { *; }
-keep class com.lordmacu.fixture.mem.** { *; }
# R8 inlinaba Config/Tardia y eliminaba Sesion (escrituras sin lectura); se conservan pero con nombres ofuscados para probar el mapping.
-keep,allowobfuscation class com.lordmacu.fixture.estado.Sesion { *; }
-keep,allowobfuscation class com.lordmacu.fixture.estado.Config { *; }
-keep,allowobfuscation class com.lordmacu.fixture.estado.Tardia { *; }
-dontwarn org.junit.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn javax.annotation.**

# StateFlow.update{} llama a compareAndSet (R8 lo inlinea y no se puede enganchar): se conserva ofuscado. setValue, LiveData y Compose se prueban sin keep (camino release real).
-keep,allowobfuscation class kotlinx.coroutines.flow.StateFlowImpl { boolean compareAndSet(java.lang.Object,java.lang.Object); }
# postValue queda inlineado en su unico llamador (limite documentado): se conserva ofuscado para cubrir state.livedata.post.
-keep,allowobfuscation class androidx.lifecycle.MutableLiveData { void postValue(java.lang.Object); }
