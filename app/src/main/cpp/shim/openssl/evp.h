/* Заглушка OpenSSL: gaster тянет EVP только для ветки decrypt, которую мы не используем. */
#ifndef ORCHARD_STUB_EVP_H
#define ORCHARD_STUB_EVP_H
#include <stddef.h>
typedef struct EVP_CIPHER_CTX EVP_CIPHER_CTX;
typedef struct EVP_CIPHER EVP_CIPHER;
static inline EVP_CIPHER_CTX *EVP_CIPHER_CTX_new(void) { return NULL; }
static inline void EVP_CIPHER_CTX_free(EVP_CIPHER_CTX *c) { (void)c; }
static inline const EVP_CIPHER *EVP_aes_256_cbc(void) { return NULL; }
static inline int EVP_DecryptInit(EVP_CIPHER_CTX *c, const EVP_CIPHER *t, const unsigned char *k, const unsigned char *iv)
{ (void)c;(void)t;(void)k;(void)iv; return 0; }
static inline int EVP_CIPHER_CTX_set_padding(EVP_CIPHER_CTX *c, int p) { (void)c;(void)p; return 0; }
static inline int EVP_DecryptUpdate(EVP_CIPHER_CTX *c, unsigned char *o, int *ol, const unsigned char *i, int il)
{ (void)c;(void)o;(void)i;(void)il; *ol = 0; return 0; }
static inline int EVP_DecryptFinal(EVP_CIPHER_CTX *c, unsigned char *o, int *ol)
{ (void)c;(void)o; *ol = 0; return 0; }
#endif
