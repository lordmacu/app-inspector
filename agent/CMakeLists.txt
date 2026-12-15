cmake_minimum_required(VERSION 3.22)
project(inspector CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(inspector SHARED src/agent.cpp src/sig.cpp src/filter.cpp src/wire.cpp src/options.cpp src/values.cpp
  src/emitter.cpp src/server.cpp src/dexscan.cpp src/valuesfmt.cpp src/hooktable.cpp src/hooks.cpp src/events.cpp src/budget.cpp src/hookspec.cpp src/launchcfg.cpp src/nativescan.cpp src/nativemem.cpp src/nativeops.cpp src/dexdump.cpp src/memwire.cpp src/statewire.cpp src/statecore.cpp src/statewatch.cpp src/statenative.cpp src/statenativecore.cpp src/ivwire.cpp src/apiwire.cpp src/classfind.cpp src/ivnet.cpp src/netcore.cpp src/urlpattern.cpp src/httpsniff.cpp src/netserve.cpp
  src/classreg.cpp src/heapcore.cpp src/handles.cpp src/heap.cpp src/memthread.cpp src/alloc.cpp src/textscan.cpp src/layoutcache.cpp src/objcopy_jni.cpp
  src/apimethods.cpp src/argcheck.cpp src/apicall.cpp src/mainrun.cpp src/bpmux.cpp src/ivcond.cpp src/ivvalue.cpp src/ivrules.cpp src/ivstate.cpp src/steps.cpp src/park.cpp src/ivbreak.cpp src/sslhook.cpp src/sslpreview.cpp src/elfsym.cpp src/elfgot.cpp src/memcap.cpp src/memcapfilter.cpp src/nettls.cpp src/nettlsemit.cpp src/nativehook.cpp src/nativehookspec.cpp src/nativehookhw_spec.cpp src/nativehookhw.cpp src/apiclasses.cpp src/classdump.cpp src/dalvikdis.cpp src/golang_symtab.cpp)
target_sources(inspector PRIVATE src/capstack.cpp src/mapscloak.cpp)
target_include_directories(inspector PRIVATE include src)
# Inline-hook Dobby vendorizado, enlazado estatico: el agente sigue siendo UN solo .so.
set(DOBBY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(Plugin.SymbolResolver OFF CACHE BOOL "" FORCE)  # resolvemos con dlsym
set(DOBBY_GENERATE_SHARED OFF CACHE BOOL "" FORCE)  # estatica: AGP no debe empaquetar libdobby.so
# Sin log de Dobby: su DEBUG_LOG (Logger::logv -> __android_log_vprint -> snprintf/malloc) corre ANTES de nuestro handler
# y reentraba al enganchar malloc/memmove (desbordamiento de pila).
add_compile_definitions(LOGGING_DISABLE)
add_subdirectory(third_party/dobby EXCLUDE_FROM_ALL)
target_link_libraries(inspector dobby log)
# El tInHit de nativehook.cpp debe ser TLS nativo: el emulado (__emutls_get_address) hace malloc en el primer acceso de cada hilo
# y, con un gancho sobre malloc, reentraba antes de armar la guardia.
set_source_files_properties(src/nativehook.cpp PROPERTIES COMPILE_OPTIONS "-fno-emulated-tls")
# Optimizado aunque la variante sea debug (app/build.gradle.kts fuerza Release); -O2 explicito despues de los flags del
# tipo de build. El agente no usa assert(): NDEBUG no le quita comprobaciones.
target_compile_options(inspector PRIVATE -O2)

if(INSPECTOR_TESTS)
  add_executable(agent_tests test/test_main.cpp test/sig_test.cpp test/filter_test.cpp test/wire_test.cpp test/ring_test.cpp
    test/options_test.cpp test/emitter_test.cpp test/preset_test.cpp test/dexscan_test.cpp test/valuesfmt_test.cpp test/hooktable_test.cpp test/budget_test.cpp test/hookstate_test.cpp test/fieldcache_test.cpp test/server_test.cpp test/hookspec_test.cpp test/launchcfg_test.cpp test/nativescan_test.cpp test/nativemem_test.cpp test/memwire_test.cpp test/statewire_test.cpp test/statecore_test.cpp test/statenative_test.cpp
    test/pintable_test.cpp test/classreg_test.cpp test/heapcore_test.cpp test/memslot_test.cpp test/memthread_test.cpp test/alloc_test.cpp test/textscan_test.cpp
    test/objcopy_test.cpp test/ratelimit_test.cpp test/layoutcache_test.cpp test/hookcat_test.cpp
    test/ivwire_test.cpp test/ivcond_test.cpp test/urlpattern_test.cpp test/httpsniff_test.cpp test/netserve_test.cpp test/netcore_test.cpp test/steps_test.cpp test/park_test.cpp test/apiwire_test.cpp test/classfind_test.cpp
    test/callslot_test.cpp test/argcheck_test.cpp test/apimethods_test.cpp test/bpmux_test.cpp test/ivstate_test.cpp test/ivvalue_test.cpp test/sslpreview_test.cpp test/elfsym_test.cpp test/nettls_test.cpp test/nativehookspec_test.cpp test/nativehookhw_spec_test.cpp test/memcapfilter_test.cpp test/memcaphook_test.cpp test/elfgot_test.cpp test/nativeops_test.cpp test/dexdump_test.cpp test/apiclasses_test.cpp test/golang_symtab_test.cpp test/dalvikdis_test.cpp
    src/sig.cpp src/filter.cpp src/wire.cpp src/options.cpp src/emitter.cpp src/server.cpp
    src/dexscan.cpp src/valuesfmt.cpp src/hooktable.cpp src/budget.cpp src/hookspec.cpp src/launchcfg.cpp src/nativescan.cpp src/nativemem.cpp src/memwire.cpp src/statewire.cpp src/statecore.cpp src/statenativecore.cpp src/handles.cpp src/classreg.cpp src/heapcore.cpp src/alloc.cpp src/textscan.cpp src/layoutcache.cpp src/nativehookspec.cpp src/nativehookhw_spec.cpp
    src/ivwire.cpp src/ivcond.cpp src/urlpattern.cpp src/httpsniff.cpp src/netserve.cpp src/netcore.cpp src/steps.cpp src/park.cpp src/apiwire.cpp src/classfind.cpp
    src/argcheck.cpp src/apimethods.cpp src/bpmux.cpp src/ivstate.cpp src/ivvalue.cpp src/sslpreview.cpp src/elfsym.cpp src/nettls.cpp src/memcapfilter.cpp src/elfgot.cpp src/nativeops.cpp src/dexdump.cpp src/apiclasses.cpp src/dalvikdis.cpp src/golang_symtab.cpp)
  target_sources(agent_tests PRIVATE test/capstack_test.cpp src/capstack.cpp)
  target_include_directories(agent_tests PRIVATE src include third_party)
  target_link_libraries(agent_tests log)
  target_compile_definitions(agent_tests PRIVATE INSPECTOR_TESTING=1)
endif()
