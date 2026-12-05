#include "argcheck.h"

#include "doctest.h"

using namespace insp;

namespace {
IValue iv(uint8_t kind) { IValue v; v.kind = kind; return v; }
ParsedSig sig(std::vector<JType> params) { ParsedSig s; s.params = std::move(params); return s; }
}  // namespace

TEST_CASE("(II)I con int,int ok; con long,int no") {
  std::string err;
  CHECK(argsMatch(sig({JType::Int, JType::Int}), {iv(IV_INT), iv(IV_INT)}, err));
  CHECK_FALSE(argsMatch(sig({JType::Int, JType::Int}), {iv(IV_LONG), iv(IV_INT)}, err));
  CHECK(err.find("long") != std::string::npos);
  CHECK(err.find("int") != std::string::npos);
}

TEST_CASE("String acepta null y String; handle va a la verificación en vivo") {
  std::string err;
  auto s = sig({JType::Object});  // p. ej. (Ljava/lang/String;)...
  CHECK(argsMatch(s, {iv(IV_NULL)}, err));
  CHECK(argsMatch(s, {iv(IV_STRING)}, err));
  CHECK(argsMatch(s, {iv(IV_HANDLE)}, err));   // el tipo real lo valida IsInstanceOf despues
  CHECK(argsMatch(s, {iv(IV_BOXED)}, err));
  CHECK_FALSE(argsMatch(s, {iv(IV_INT)}, err));  // un primitivo no va a un objeto
  CHECK(argsMatch(sig({JType::Array}), {iv(IV_HANDLE)}, err));
}

TEST_CASE("cantidad distinta se rechaza con mensaje") {
  std::string err;
  CHECK_FALSE(argsMatch(sig({JType::Int, JType::Int}), {iv(IV_INT)}, err));
  CHECK(err.find("2") != std::string::npos);
  CHECK(err.find("1") != std::string::npos);
  CHECK(argsMatch(sig({}), {}, err));  // sin parametros
}

TEST_CASE("cada primitivo exige su kind") {
  std::string err;
  CHECK(argsMatch(sig({JType::Bool}), {iv(IV_BOOL)}, err));
  CHECK(argsMatch(sig({JType::Long}), {iv(IV_LONG)}, err));
  CHECK_FALSE(argsMatch(sig({JType::Float}), {iv(IV_DOUBLE)}, err));
  CHECK_FALSE(argsMatch(sig({JType::Char}), {iv(IV_INT)}, err));
}

TEST_CASE("arreglos literales solo van a parametros de arreglo") {
  std::string err;
  for (uint8_t k : {IV_BYTES, IV_INTS, IV_LONGS, IV_STRINGS}) {
    CHECK(argsMatch(sig({JType::Array}), {iv(k)}, err));
    CHECK_FALSE(argsMatch(sig({JType::Object}), {iv(k)}, err));
    CHECK_FALSE(argsMatch(sig({JType::Int}), {iv(k)}, err));
  }
  argsMatch(sig({JType::Object}), {iv(IV_BYTES)}, err);
  CHECK(err.find("byte[]") != std::string::npos);
}
