#pragma once
#include <string_view>
#include <vector>

namespace insp {

enum class JType : char { Void='V', Bool='Z', Byte='B', Char='C', Short='S', Int='I', Long='J', Float='F', Double='D', Object='L', Array='[' };

struct ParsedSig { std::vector<JType> params; JType ret = JType::Void; };

// false si la firma esta mal formada.
bool parseSignature(std::string_view sig, ParsedSig& out);

// Slot (registro dex) de cada parametro, sin this. Los "ins" son los ultimos argsSize registros.
std::vector<int> argSlots(const ParsedSig& s, bool isStatic, int maxLocals, int argsSize);

}  // namespace insp
