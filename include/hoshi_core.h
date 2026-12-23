#ifndef HOSHI_CORE_H
#define HOSHI_CORE_H

#ifdef __cplusplus
extern "C" {
#endif

/* Pass a NUL-terminated UTF-8 JSON request. Free the result with hoshi_core_free. */
char *hoshi_core_call(const char *request);
void hoshi_core_free(char *response);

#ifdef __cplusplus
}
#endif

#endif
