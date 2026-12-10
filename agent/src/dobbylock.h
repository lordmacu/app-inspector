#pragma once
#include <mutex>
namespace insp {
// Dobby no es thread-safe: lock hoja global, solo alrededor de DobbyHook/Instrument/Destroy (nunca en handlers).
inline std::mutex& dobbyMutex() { static std::mutex m; return m; }
}  // namespace insp
