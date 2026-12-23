// C interface of the Rust engine; see engine/src/ffi.rs.
#pragma once
#include <stddef.h>
#include <stdint.h>
typedef struct Djvu Djvu;
char *leafmark_call(const char *request);
void leafmark_free(char *s);
Djvu *leafmark_djvu_open(const char *path);
void leafmark_djvu_close(Djvu *d);
char *leafmark_djvu_info(const Djvu *d);
char *leafmark_djvu_text(const Djvu *d, size_t page);
uint8_t *leafmark_djvu_render(const Djvu *d, size_t page, uint32_t width, uint32_t *w, uint32_t *h);
void leafmark_pixels_free(uint8_t *p, size_t len);
