#pragma once
#include "jvmti.h"

namespace insp {

// Linea de `location` (la entrada con el mayor start_location <= location); -1 si no hay tabla (APK release) o es nativo.
inline int lineOfLocation(jvmtiEnv* ti, jmethodID m, jlocation location) {
  jint n = 0;
  jvmtiLineNumberEntry* tab = nullptr;
  if (ti->GetLineNumberTable(m, &n, &tab) != JVMTI_ERROR_NONE || !tab) return -1;
  int line = -1;
  jlocation best = -1;
  for (jint i = 0; i < n; i++)
    if (tab[i].start_location <= location && tab[i].start_location >= best) { best = tab[i].start_location; line = tab[i].line_number; }
  ti->Deallocate(reinterpret_cast<unsigned char*>(tab));
  return line;
}

}  // namespace insp
