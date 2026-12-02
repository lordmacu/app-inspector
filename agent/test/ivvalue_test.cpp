#include <string>

#include "doctest.h"
#include "ivvalue.h"

using namespace insp;

namespace {
IValue V(uint8_t kind, int64_t i = 0) { IValue v; v.kind = kind; v.i = i; return v; }
IValue Str(const char* s) { IValue v; v.kind = IV_STRING; v.s = s; return v; }
IValue Box(const char* sig, uint8_t kind, int64_t i) {
  IValue v; v.kind = IV_BOXED; v.boxSig = sig; v.boxed = std::make_unique<IValue>(V(kind, i)); return v;
}
}  // namespace

TEST_CASE("UTF-8: validos, invalidos y conversion a UTF-16 ida y vuelta") {
  CHECK(validUtf8(""));
  CHECK(validUtf8("mundo"));
  CHECK(validUtf8("\xC3\xB1"));                 // ñ
  CHECK(validUtf8("\xF0\x9F\x98\x80"));         // emoji (par sustituto en UTF-16)
  CHECK(validUtf8(std::string("a\0b", 3)));     // NUL es UTF-8 valido (NewString lo acepta; NewStringUTF no)
  CHECK_FALSE(validUtf8("\xC3"));               // cortado
  CHECK_FALSE(validUtf8("\xC0\x80"));           // NUL sobrelargo (UTF-8 modificado)
  CHECK_FALSE(validUtf8("\xED\xA0\x80"));       // sustituto
  CHECK_FALSE(validUtf8("\xF4\x90\x80\x80"));   // > U+10FFFF
  CHECK_FALSE(validUtf8("\xFF"));
  CHECK_FALSE(validUtf8("\x80"));
  std::u16string u;
  REQUIRE(utf8ToUtf16("h\xC3\xB1\xF0\x9F\x98\x80", u));
  CHECK(u.size() == 4);
  std::string back;
  utf16ToUtf8(reinterpret_cast<const jchar*>(u.data()), u.size(), back);
  CHECK(back == "h\xC3\xB1\xF0\x9F\x98\x80");
  jchar lone[] = {0xD800, 'a'};
  utf16ToUtf8(lone, 2, back);
  CHECK(back == "\xEF\xBF\xBD" "a");  // sustituto suelto -> U+FFFD
}

TEST_CASE("ivFitsType: primitivos, void, String, boxed y handle") {
  CHECK(ivFitsType("I", V(IV_INT, 99)));
  CHECK(ivFitsType("J", V(IV_INT, 99)));
  CHECK(ivFitsType("Z", V(IV_BOOL, 1)));
  CHECK_FALSE(ivFitsType("Z", V(IV_INT, 1)));
  CHECK_FALSE(ivFitsType("I", V(IV_LONG, 1)));
  CHECK(ivFitsType("B", V(IV_INT, -128)));
  CHECK_FALSE(ivFitsType("B", V(IV_INT, 128)));
  CHECK_FALSE(ivFitsType("C", V(IV_INT, -1)));
  CHECK(ivFitsType("V", V(IV_NULL)));
  CHECK_FALSE(ivFitsType("V", V(IV_INT, 0)));
  CHECK_FALSE(ivFitsType("I", V(IV_NULL)));
  CHECK(ivFitsType("Ljava/lang/String;", Str("x")));
  CHECK(ivFitsType("Ljava/lang/CharSequence;", Str("x")));
  CHECK_FALSE(ivFitsType("Lcom/x/Y;", Str("x")));
  CHECK_FALSE(ivFitsType("[B", Str("x")));
  CHECK(ivFitsType("[B", V(IV_NULL)));
  CHECK(ivFitsType("Lcom/x/Y;", V(IV_HANDLE, 0)));
  CHECK(ivFitsType("Ljava/lang/Integer;", Box("Ljava/lang/Integer;", IV_INT, 7)));
  CHECK(ivFitsType("Ljava/lang/Number;", Box("Ljava/lang/Integer;", IV_INT, 7)));
  CHECK_FALSE(ivFitsType("Ljava/lang/Number;", Box("Ljava/lang/Boolean;", IV_BOOL, 1)));
  CHECK_FALSE(ivFitsType("Ljava/lang/Long;", Box("Ljava/lang/Integer;", IV_INT, 7)));
  CHECK_FALSE(ivFitsType("", V(IV_INT)));
}

TEST_CASE("ivValueText y ivPrimitive") {
  CHECK(ivValueText(V(IV_INT, 99)) == "99");
  CHECK(ivValueText(V(IV_BOOL, 1)) == "true");
  CHECK(ivValueText(V(IV_NULL)) == "null");
  CHECK(ivValueText(Str("mundo")) == "\"mundo\"");
  IValue h; h.kind = IV_HANDLE; h.handle = 5;
  CHECK(ivValueText(h) == "#5");
  CHECK(ivValueText(Box("Ljava/lang/Integer;", IV_INT, 7)) == "Ljava/lang/Integer;(7)");
  CHECK(ivPrimitive('J', V(IV_INT, -3)).j == -3);
  CHECK(ivPrimitive('Z', V(IV_BOOL, 1)).z == JNI_TRUE);
  IValue f; f.kind = IV_FLOAT; f.d = 1.5;
  CHECK(ivPrimitive('D', f).d == 1.5);
  CHECK(ivPrimitive('F', V(IV_INT, 2)).f == 2.0f);
}
