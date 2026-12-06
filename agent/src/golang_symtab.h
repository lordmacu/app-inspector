#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace insp {

// Resolucion de simbolos de un binario Go por su `.gopclntab` (el mapa PC->funcion que el runtime usa para panics/stacks):
// da `crypto/sha256.block` en vez de un `modulo+0xOFF` opaco aunque el .symtab ELF este strippeado. Solo nombres de funcion
// (no lineas ni ficheros). Piezas PURAS (sin memoria del proceso): el llamador pasa los bytes del pclntab ya mapeados.

struct GoSym {
  uint64_t entry;    // direccion de inicio de la funcion, en el MISMO espacio que los valores del pclntab
  std::string name;  // nombre completo ("crypto/sha256.block", "main.main"...)
};

// Resultado de parsear un pclntab. `funcs` ordenadas por `entry` ascendente; `textEnd` = fin del .text (del centinela del
// functab). Leido de la memoria del proceso, los `entry` vienen ya relocados (direcciones de runtime); de un fichero, link-time.
struct GoPcln {
  std::vector<GoSym> funcs;
  uint64_t textEnd = 0;
  bool ok = false;
};

// Parsea el pclntab en [data, data+n). Reconoce Go 1.16/1.17 (magic 0xfffffffa), 1.18/1.19 (0xfffffff0) y 1.20+ (0xfffffff1);
// solo ptrSize 8 (64 bits). ok=false ante magic desconocido (incl. 0xfffffffb de Go <= 1.15), pad roto, ptrSize != 8, o campos
// que se salen del buffer -> el llamador cae a `modulo+0xOFF`.
GoPcln goParsePclntab(const uint8_t* data, size_t n);

// Nombre de la funcion que contiene `pc` (entry <= pc < siguiente entry, y pc < textEnd), o "" si cae fuera. Busqueda binaria.
std::string goFuncAt(const GoPcln& t, uint64_t pc);

// Primer offset en [data, data+n) (alineado a 8 B) con un pcHeader valido (magic conocido + pad 0 + minLC in {1,2,4} +
// ptrSize 8), o SIZE_MAX. Para localizar el pclntab cuando la seccion ELF esta strippeada: se escanea .rodata.
size_t goFindPclntab(const uint8_t* data, size_t n);

// Escanea [data, data+n) probando CADA candidato de pcHeader alineado: si uno casa la firma pero el parseo falla, reanuda en
// el siguiente (bytes de .rodata pueden casar la firma por azar antes del .gopclntab real). Devuelve el primero que parsea, o
// un GoPcln !ok si ninguno. Si ninguno parsea y `truncatedAt` != nullptr, deja ahi el offset de la ULTIMA cabecera valida que
// no parseo (candidata a estar cortada por el final del buffer: el llamador puede reintentar leyendo desde esa direccion con
// una ventana completa). SIZE_MAX si no hubo ninguna cabecera valida. Puro.
GoPcln goScanPclntab(const uint8_t* data, size_t n, size_t* truncatedAt = nullptr);

}  // namespace insp
