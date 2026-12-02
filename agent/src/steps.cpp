#include "steps.h"

namespace insp {

StepAction stepDecide(const StepState& s, int depth, const void* method, int32_t line) {
  if (depth < s.startDepth) return StepAction::Stop;               // el metodo volvio al llamador (cualquier modo)
  if (s.mode == kStepOut) return StepAction::Continue;
  if (depth > s.startDepth) return s.mode == kStepInto ? StepAction::Stop : StepAction::Continue;   // entro a otro metodo
  if (method != s.startMethod) return StepAction::Stop;            // misma profundidad en otro metodo (volvio y volvio a entrar)
  return line != s.startLine ? StepAction::Stop : StepAction::Continue;
}

}  // namespace insp
