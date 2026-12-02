#include "heapcore.h"

#include <algorithm>

namespace insp {

std::string_view histoSig(uint32_t id, const ClassRegistry& reg) {
  const std::string* s = id ? reg.sig(id) : nullptr;
  return s ? std::string_view(*s) : kOtherClasses;
}

std::vector<std::tuple<uint32_t, uint64_t, uint64_t>> HistoAcc::top(size_t n, const ClassRegistry& reg) const {
  std::vector<std::tuple<uint32_t, uint64_t, uint64_t>> rows;
  for (size_t id = 0; id < count.size(); id++)
    if (count[id]) rows.emplace_back(static_cast<uint32_t>(id), count[id], bytes[id]);
  auto less = [&](const auto& a, const auto& b) {
    if (std::get<2>(a) != std::get<2>(b)) return std::get<2>(a) > std::get<2>(b);
    return histoSig(std::get<0>(a), reg) < histoSig(std::get<0>(b), reg);
  };
  size_t k = std::min(n, rows.size());
  std::partial_sort(rows.begin(), rows.begin() + static_cast<std::ptrdiff_t>(k), rows.end(), less);
  rows.resize(k);
  return rows;
}

std::vector<FieldRef> orderFields(const std::vector<ClassFields>& chainFromReal) {
  std::vector<FieldRef> out;
  for (size_t c = 0; c < chainFromReal.size(); c++)
    for (const FieldDecl& f : chainFromReal[c].fields)
      // shadow$_klass_/shadow$_monitor_ de java.lang.Object son internos de ART (clase y lock word): no se muestran.
      if (!f.isStatic && f.name.rfind("shadow$_", 0) != 0) out.push_back(FieldRef{f.name, f.sig, f.id, static_cast<uint32_t>(c)});
  return out;
}

std::vector<FieldRef> orderStatics(const ClassFields& declared) {
  std::vector<FieldRef> out;
  for (const FieldDecl& f : declared.fields)
    if (f.isStatic) out.push_back(FieldRef{f.name, f.sig, f.id, 0});
  return out;
}

std::string jvmtiFieldName(const std::vector<ClassFields>& chainFromReal, uint32_t interfaceFields, int32_t index) {
  if (index < 0 || static_cast<uint32_t>(index) < interfaceFields) return {};
  size_t i = static_cast<uint32_t>(index) - interfaceFields;
  for (auto c = chainFromReal.rbegin(); c != chainFromReal.rend(); ++c) {  // desde java.lang.Object
    if (i < c->fields.size()) return c->fields[i].name;
    i -= c->fields.size();
  }
  return {};
}

uint8_t refKind(jvmtiHeapReferenceKind k) {
  switch (k) {
    case JVMTI_HEAP_REFERENCE_JNI_GLOBAL: return 1;
    case JVMTI_HEAP_REFERENCE_SYSTEM_CLASS: return 2;
    case JVMTI_HEAP_REFERENCE_THREAD: return 3;
    case JVMTI_HEAP_REFERENCE_STACK_LOCAL:
    case JVMTI_HEAP_REFERENCE_JNI_LOCAL: return 4;
    case JVMTI_HEAP_REFERENCE_MONITOR: return 5;
    case JVMTI_HEAP_REFERENCE_OTHER: return 6;
    default: return 0;  // FIELD, ARRAY_ELEMENT, STATIC_FIELD y el resto de referencias desde un objeto
  }
}

}  // namespace insp
