/*
 * Proof-of-work search for SQLChain miners (sqlchaind/powsearch.py builds and loads this file).
 *
 * A proof of work is a nonce such that sha256(block_hash || nonce), read as a 256-bit big-endian
 * number, is below the target 2^256 / difficulty (sqlchaind/tx.py, pow_target). The nonce is 8
 * bytes, signed big-endian. The message is 40 bytes, so every hash is one SHA-256 block:
 *
 *   W0..W7    the block hash: the same for every nonce
 *   W8, W9    the nonce (high and low 32 bits)
 *   W10..W15  padding: 0x80000000, four zero words, the length 320
 *
 * What this saves over hashing each message from scratch:
 *   - rounds 0 to 7 use only W0..W7: they are done once per search (the "midstate");
 *   - the parts of the message schedule that use only constant words are computed once;
 *   - LANES nonces are hashed at a time in vector registers (GCC/Clang vector extensions:
 *     AVX2 or SSE2 on x86-64, NEON on ARM, plain code elsewhere);
 *   - only the first word of the hash is compared, for all lanes at once. A lane whose first
 *     word does not exceed the target's is hashed again in full and compared exactly.
 *
 * Nothing here decides validity: nodes check every proof with sqlchain.meets_difficulty().
 */

#include <stdint.h>
#include <string.h>

#ifndef LANES
#define LANES 8
#endif

typedef uint32_t vu __attribute__((vector_size(4 * LANES)));

static const uint32_t K[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
};

static const uint32_t IV[8] = {
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
};

#define ROTR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))
#define BS0(x) (ROTR(x, 2) ^ ROTR(x, 13) ^ ROTR(x, 22))
#define BS1(x) (ROTR(x, 6) ^ ROTR(x, 11) ^ ROTR(x, 25))
#define SS0(x) (ROTR(x, 7) ^ ROTR(x, 18) ^ ((x) >> 3))
#define SS1(x) (ROTR(x, 17) ^ ROTR(x, 19) ^ ((x) >> 10))
#define CH(e, f, g) ((g) ^ ((e) & ((f) ^ (g))))
#define MAJ(a, b, c) (((a) & (b)) | ((c) & ((a) | (b))))

#define ROUND(a, b, c, d, e, f, g, h, kw)                 \
    do {                                                  \
        t1 = (h) + BS1(e) + CH(e, f, g) + (kw);           \
        t2 = BS0(a) + MAJ(a, b, c);                       \
        (d) += t1;                                        \
        (h) = t1 + t2;                                    \
    } while (0)

static uint32_t be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

/* One SHA-256 compression from the initial state; the 16 message words are given. */
static void compress(const uint32_t w_in[16], uint32_t out[8]) {
    uint32_t w[64], s[8], t1, t2;
    memcpy(w, w_in, 64);
    for (int t = 16; t < 64; t++)
        w[t] = SS1(w[t - 2]) + w[t - 7] + SS0(w[t - 15]) + w[t - 16];
    memcpy(s, IV, sizeof s);
    for (int t = 0; t < 64; t++) {
        ROUND(s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7], K[t] + w[t]);
        uint32_t h = s[7];
        memmove(s + 1, s, 7 * sizeof(uint32_t));
        s[0] = h;
    }
    for (int i = 0; i < 8; i++)
        out[i] = s[i] + IV[i];
}

static void message(const uint8_t prefix[32], int64_t nonce, uint32_t w[16]) {
    for (int i = 0; i < 8; i++)
        w[i] = be32(prefix + 4 * i);
    w[8] = (uint32_t)((uint64_t)nonce >> 32);
    w[9] = (uint32_t)nonce;
    w[10] = 0x80000000u;
    w[11] = w[12] = w[13] = w[14] = 0;
    w[15] = 320;
}

/* sha256(prefix || be64(nonce)) into out[32], through the same code the search uses to check. */
void sqlchain_pow_hash(const uint8_t prefix[32], int64_t nonce, uint8_t out[32]) {
    uint32_t w[16], h[8];
    message(prefix, nonce, w);
    compress(w, h);
    for (int i = 0; i < 8; i++) {
        out[4 * i] = h[i] >> 24;
        out[4 * i + 1] = h[i] >> 16;
        out[4 * i + 2] = h[i] >> 8;
        out[4 * i + 3] = h[i];
    }
}

static int below(const uint8_t prefix[32], int64_t nonce, const uint32_t target[8]) {
    uint32_t w[16], h[8];
    message(prefix, nonce, w);
    compress(w, h);
    for (int i = 0; i < 8; i++)
        if (h[i] != target[i])
            return h[i] < target[i];
    return 0;
}

int sqlchain_pow_lanes(void) { return LANES; }

/*
 * Scan nonces start .. start + count - 1 (0 <= start, start + count <= 2^63). Returns the first
 * nonce found whose hash is below target (32 bytes, big-endian), or -1 if there is none.
 */
int64_t sqlchain_pow_search(const uint8_t prefix[32], const uint8_t target_be[32], int64_t start,
                            int64_t count) {
    uint32_t w[16], tg[8], m[8], t1, t2;
    message(prefix, 0, w);
    for (int i = 0; i < 8; i++)
        tg[i] = be32(target_be + 4 * i);

    /* Midstate: rounds 0..7 depend on the block hash only. */
    memcpy(m, IV, sizeof m);
    for (int t = 0; t < 8; t++) {
        ROUND(m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], K[t] + w[t]);
        uint32_t h = m[7];
        memmove(m + 1, m, 7 * sizeof(uint32_t));
        m[0] = h;
    }

    /* Message schedule terms that use constant words only (W10..W15 are padding). */
    const uint32_t c16 = SS0(w[1]) + w[0];                          /* W16 = W9 + c16 */
    const uint32_t w17 = SS1(w[15]) + w[10] + SS0(w[2]) + w[1];
    const uint32_t c18 = SS0(w[3]) + w[2];                          /* W18 = s1(W16) + c18 */
    const uint32_t w19 = SS1(w17) + SS0(w[4]) + w[3];
    const uint32_t c20 = SS0(w[5]) + w[4];                          /* W20 = s1(W18) + c20 */
    const uint32_t w21 = SS1(w19) + SS0(w[6]) + w[5];
    const uint32_t c22 = w[15] + SS0(w[7]) + w[6];                  /* W22 = s1(W20) + c22 */
    const uint32_t c23 = SS1(w21) + w[7];                           /* W23 = W16 + s0(W8) + c23 */
    const uint32_t s0w10 = SS0(w[10]), s0w15 = SS0(w[15]);

    vu lane;
    for (int i = 0; i < LANES; i++)
        lane[i] = (uint32_t)i;
    const int64_t end = start + count;

    for (int64_t base = start; base < end; base += LANES) {
        uint32_t hi0 = (uint32_t)((uint64_t)base >> 32), lo0 = (uint32_t)base;
        vu W8, W9 = lane + lo0;
        /* Lanes past a 2^32 boundary carry into the high word. */
        W8 = (vu){} + hi0;
        W8 += (vu)(W9 < ((vu){} + lo0)) & 1;

        vu a = (vu){} + m[0], b = (vu){} + m[1], c = (vu){} + m[2], d = (vu){} + m[3];
        vu e = (vu){} + m[4], f = (vu){} + m[5], g = (vu){} + m[6], h = (vu){} + m[7];
        vu t1, t2;

        ROUND(a, b, c, d, e, f, g, h, W8 + K[8]);
        ROUND(h, a, b, c, d, e, f, g, W9 + K[9]);
        ROUND(g, h, a, b, c, d, e, f, (vu){} + (0x80000000u + K[10]));
        ROUND(f, g, h, a, b, c, d, e, (vu){} + K[11]);
        ROUND(e, f, g, h, a, b, c, d, (vu){} + K[12]);
        ROUND(d, e, f, g, h, a, b, c, (vu){} + K[13]);
        ROUND(c, d, e, f, g, h, a, b, (vu){} + K[14]);
        ROUND(b, c, d, e, f, g, h, a, (vu){} + (320u + K[15]));

        /* W16..W31 (W[t & 15]): the terms with constant words are folded in. */
        vu W[16];
        W[0] = W9 + c16;
        W[1] = (vu){} + w17;
        W[2] = SS1(W[0]) + c18;
        W[3] = (vu){} + w19;
        W[4] = SS1(W[2]) + c20;
        W[5] = (vu){} + w21;
        W[6] = SS1(W[4]) + c22;
        W[7] = W[0] + SS0(W8) + c23;
        W[8] = SS1(W[6]) + W[1] + SS0(W9) + W8;
        W[9] = SS1(W[7]) + W[2] + s0w10 + W9;
        W[10] = SS1(W[8]) + W[3] + 0x80000000u;
        W[11] = SS1(W[9]) + W[4];
        W[12] = SS1(W[10]) + W[5];
        W[13] = SS1(W[11]) + W[6];
        W[14] = SS1(W[12]) + W[7] + s0w15;
        W[15] = SS1(W[13]) + W[8] + SS0(W[0]) + 320u;

/* W32..W63, in place of W[t - 16]. */
#define NEXT(t) (W[(t) & 15] += SS1(W[((t) - 2) & 15]) + W[((t) - 7) & 15] + SS0(W[((t) - 15) & 15]))
#pragma GCC unroll 6
        for (int t = 16; t < 64; t += 8) {
            if (t >= 32) {
                NEXT(t); NEXT(t + 1); NEXT(t + 2); NEXT(t + 3);
                NEXT(t + 4); NEXT(t + 5); NEXT(t + 6); NEXT(t + 7);
            }
            ROUND(a, b, c, d, e, f, g, h, W[t & 15] + K[t]);
            ROUND(h, a, b, c, d, e, f, g, W[(t + 1) & 15] + K[t + 1]);
            ROUND(g, h, a, b, c, d, e, f, W[(t + 2) & 15] + K[t + 2]);
            ROUND(f, g, h, a, b, c, d, e, W[(t + 3) & 15] + K[t + 3]);
            ROUND(e, f, g, h, a, b, c, d, W[(t + 4) & 15] + K[t + 4]);
            ROUND(d, e, f, g, h, a, b, c, W[(t + 5) & 15] + K[t + 5]);
            ROUND(c, d, e, f, g, h, a, b, W[(t + 6) & 15] + K[t + 6]);
            ROUND(b, c, d, e, f, g, h, a, W[(t + 7) & 15] + K[t + 7]);
        }
#undef NEXT

        vu h0 = a + IV[0];
        vu hit = (vu)(h0 <= ((vu){} + tg[0]));
        uint32_t any = 0;
        for (int i = 0; i < LANES; i++)
            any |= hit[i];
        if (__builtin_expect(any != 0, 0)) {
            for (int i = 0; i < LANES; i++) {
                int64_t n = base + i;
                if (hit[i] && n < end && below(prefix, n, tg))
                    return n;
            }
        }
    }
    return -1;
}
