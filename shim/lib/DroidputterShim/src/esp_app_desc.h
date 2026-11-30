// ESP-IDF 5 split the app description out of esp_ota_ops.h into this header (esp_app_get_description()).
// The shim builds on arduino-esp32 2.0.17 = ESP-IDF 4.4, where the same struct and calls live in esp_app_format.h /
// esp_ota_ops.h under their 4.4 names. Apps written for the 3.x core include this header; it maps the 5.x names
// onto 4.4 so they compile unchanged. Found through the overlay's `-I .../DroidputterShim/src` (tools/overlay.py).
// CI 2026-11-29: 5 of 5 builds of one catalog app stopped at "esp_app_desc.h: No such file or directory".
#pragma once
#include "esp_app_format.h"
#include "esp_ota_ops.h"

#ifdef __cplusplus
extern "C" {
#endif

static inline const esp_app_desc_t *esp_app_get_description(void) { return esp_ota_get_app_description(); }

static inline int esp_app_get_elf_sha256(char *dst, size_t size) { return esp_ota_get_app_elf_sha256(dst, size); }

#ifdef __cplusplus
}
#endif
