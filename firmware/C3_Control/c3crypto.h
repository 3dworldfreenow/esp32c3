// c3crypto.h - small, dependency-free crypto for board-to-board frames
//   ChaCha20 (RFC 8439) for encryption, SipHash-2-4 (64-bit) for the signature.
//   Frame: 'C' '3' 0x01 | nonce[12] | ciphertext | tag[8]
#pragma once
#include <stdint.h>
#include <string.h>
#include <stddef.h>

namespace c3 {

static inline uint32_t rotl32(uint32_t v, int c) { return (v << c) | (v >> (32 - c)); }
static inline uint64_t rotl64(uint64_t v, int c) { return (v << c) | (v >> (64 - c)); }
static inline uint32_t le32(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static inline uint64_t le64(const uint8_t *p) { return (uint64_t)le32(p) | ((uint64_t)le32(p + 4) << 32); }

#define C3_QR(a, b, c, d) \
  a += b; d ^= a; d = rotl32(d, 16); \
  c += d; b ^= c; b = rotl32(b, 12); \
  a += b; d ^= a; d = rotl32(d, 8);  \
  c += d; b ^= c; b = rotl32(b, 7);

inline void chachaBlock(const uint8_t key[32], uint32_t counter, const uint8_t nonce[12], uint8_t out[64]) {
  uint32_t s[16] = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};
  for (int i = 0; i < 8; i++) s[4 + i] = le32(key + 4 * i);
  s[12] = counter;
  for (int i = 0; i < 3; i++) s[13 + i] = le32(nonce + 4 * i);
  uint32_t x[16];
  memcpy(x, s, sizeof(x));
  for (int i = 0; i < 10; i++) {
    C3_QR(x[0], x[4], x[8], x[12]) C3_QR(x[1], x[5], x[9], x[13])
    C3_QR(x[2], x[6], x[10], x[14]) C3_QR(x[3], x[7], x[11], x[15])
    C3_QR(x[0], x[5], x[10], x[15]) C3_QR(x[1], x[6], x[11], x[12])
    C3_QR(x[2], x[7], x[8], x[13]) C3_QR(x[3], x[4], x[9], x[14])
  }
  for (int i = 0; i < 16; i++) {
    uint32_t v = x[i] + s[i];
    out[4 * i] = v; out[4 * i + 1] = v >> 8; out[4 * i + 2] = v >> 16; out[4 * i + 3] = v >> 24;
  }
}

// XOR data with the ChaCha20 key stream (encrypt == decrypt)
inline void chacha20(const uint8_t key[32], const uint8_t nonce[12], uint32_t counter, uint8_t *data, size_t len) {
  uint8_t ks[64];
  while (len) {
    chachaBlock(key, counter++, nonce, ks);
    size_t n = len < 64 ? len : 64;
    for (size_t i = 0; i < n; i++) data[i] ^= ks[i];
    data += n;
    len -= n;
  }
}

#define C3_SR \
  v0 += v1; v1 = rotl64(v1, 13); v1 ^= v0; v0 = rotl64(v0, 32); \
  v2 += v3; v3 = rotl64(v3, 16); v3 ^= v2;                       \
  v0 += v3; v3 = rotl64(v3, 21); v3 ^= v0;                       \
  v2 += v1; v1 = rotl64(v1, 17); v1 ^= v2; v2 = rotl64(v2, 32);

inline uint64_t siphash(const uint8_t key[16], const uint8_t *in, size_t len) {
  uint64_t k0 = le64(key), k1 = le64(key + 8);
  uint64_t v0 = 0x736f6d6570736575ULL ^ k0, v1 = 0x646f72616e646f6dULL ^ k1;
  uint64_t v2 = 0x6c7967656e657261ULL ^ k0, v3 = 0x7465646279746573ULL ^ k1;
  uint64_t b = ((uint64_t)len) << 56;
  size_t full = len & ~(size_t)7;
  for (size_t i = 0; i < full; i += 8) {
    uint64_t m = le64(in + i);
    v3 ^= m; C3_SR C3_SR v0 ^= m;
  }
  for (size_t i = full; i < len; i++) b |= ((uint64_t)in[i]) << (8 * (i - full));
  v3 ^= b; C3_SR C3_SR v0 ^= b;
  v2 ^= 0xff;
  C3_SR C3_SR C3_SR C3_SR
  return v0 ^ v1 ^ v2 ^ v3;
}

struct Keys { uint8_t enc[32]; uint8_t mac[16]; };

// Derive both keys from the network key text
inline void deriveKeys(const char *netkey, Keys &k) {
  static const uint8_t kdf[16] = {'C', '3', '-', 'n', 'e', 't', '-', 'k', 'd', 'f', '-', 'v', '1', '.', '0', '!'};
  uint8_t buf[80];
  size_t n = strlen(netkey);
  if (n > 70) n = 70;
  memcpy(buf, netkey, n);
  uint8_t outb[48];
  for (int i = 0; i < 6; i++) {
    buf[n] = (uint8_t)i;
    uint64_t h = siphash(kdf, buf, n + 1);
    for (int j = 0; j < 8; j++) outb[i * 8 + j] = h >> (8 * j);
  }
  memcpy(k.enc, outb, 32);
  memcpy(k.mac, outb + 32, 16);
}

static const size_t OVERHEAD = 3 + 12 + 8;

// Build a frame. Returns frame length, or 0 if it does not fit.
inline size_t seal(const Keys &k, const uint8_t nonce[12], const uint8_t *plain, size_t len, uint8_t *out, size_t outMax) {
  if (len + OVERHEAD > outMax) return 0;
  out[0] = 'C'; out[1] = '3'; out[2] = 1;
  memcpy(out + 3, nonce, 12);
  memcpy(out + 15, plain, len);
  chacha20(k.enc, nonce, 1, out + 15, len);
  uint64_t t = siphash(k.mac, out, 15 + len);
  for (int j = 0; j < 8; j++) out[15 + len + j] = t >> (8 * j);
  return len + OVERHEAD;
}

// Check and decrypt a frame. Returns plaintext length, or -1 if it is not a valid frame.
inline int open(const Keys &k, const uint8_t *in, size_t len, uint8_t *plain, size_t plainMax) {
  if (len < OVERHEAD || in[0] != 'C' || in[1] != '3' || in[2] != 1) return -1;
  size_t n = len - OVERHEAD;
  if (n > plainMax) return -1;
  uint64_t t = siphash(k.mac, in, 15 + n);
  uint8_t diff = 0;
  for (int j = 0; j < 8; j++) diff |= in[15 + n + j] ^ (uint8_t)(t >> (8 * j));
  if (diff) return -1;
  memcpy(plain, in + 15, n);
  chacha20(k.enc, in + 3, 1, plain, n);
  return (int)n;
}

}  // namespace c3
