#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace insp {

// BigInteger -> hex con signo. magBE = BigInteger.mag (big-endian, sin ceros a la izquierda). Acota a ~512 chars.
std::string bigIntHex(int signum, const std::vector<uint32_t>& magBE);

}  // namespace insp
