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

# Contenedores estandar (Task 19): R8 inlinea/fusiona estos metodos; se conservan (ofuscados) para que el preset los encuentre con el mapping.
-keep,allowobfuscation class kotlinx.coroutines.flow.StateFlowImpl { void setValue(java.lang.Object); boolean compareAndSet(java.lang.Object,java.lang.Object); }
-keep,allowobfuscation class androidx.compose.runtime.SnapshotMutableStateImpl { void setValue(java.lang.Object); }
-keep,allowobfuscation class androidx.lifecycle.MutableLiveData { void setValue(java.lang.Object); void postValue(java.lang.Object); }
