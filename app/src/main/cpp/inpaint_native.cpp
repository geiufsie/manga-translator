#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace {

static constexpr float kFeatherLut[10] = {
    0.0f,
    1.5f / 9.0f,
    3.0f / 9.0f,
    4.5f / 9.0f,
    6.0f / 9.0f,
    7.5f / 9.0f,
    1.0f,
    1.0f,
    1.0f,
    1.0f
};

inline int32_t clampInt(int32_t v, int32_t lo, int32_t hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float clampFloat(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline int32_t roundToInt(float v) {
    return static_cast<int32_t>(std::lround(v));
}

inline float teleaSolveQuad(
    const uint8_t* flags,
    const float* dist,
    int w, int h,
    int y1, int x1,
    int y2, int x2,
    uint8_t known,
    float inf
) {
    const bool ok1 = (x1 >= 0 && x1 < w && y1 >= 0 && y1 < h && flags[y1 * w + x1] == known);
    const bool ok2 = (x2 >= 0 && x2 < w && y2 >= 0 && y2 < h && flags[y2 * w + x2] == known);
    if (ok1 && ok2) {
        const float t1 = dist[y1 * w + x1];
        const float t2 = dist[y2 * w + x2];
        const float diff = t1 - t2;
        const float disc = 2.0f - diff * diff;
        if (disc >= 0.0f) {
            const float s = (t1 + t2 + std::sqrt(disc)) * 0.5f;
            if (s >= t1 && s >= t2) return s;
        }
        return std::min(t1, t2) + 1.0f;
    }
    if (ok1) return dist[y1 * w + x1] + 1.0f;
    if (ok2) return dist[y2 * w + x2] + 1.0f;
    return inf;
}

inline float teleaSolveEikonal(
    const uint8_t* flags,
    const float* dist,
    int w, int h,
    int idx, int px, int py,
    uint8_t known,
    float inf
) {
    const bool lOk = px > 0 && flags[idx - 1] == known;
    const bool rOk = px < w - 1 && flags[idx + 1] == known;
    const bool uOk = py > 0 && flags[idx - w] == known;
    const bool dOk = py < h - 1 && flags[idx + w] == known;
    const float tL = lOk ? dist[idx - 1] : inf;
    const float tR = rOk ? dist[idx + 1] : inf;
    const float tU = uOk ? dist[idx - w] : inf;
    const float tD = dOk ? dist[idx + w] : inf;

    auto pairSolve = [inf](float t1, bool ok1, float t2, bool ok2) -> float {
        if (ok1 && ok2) {
            const float diff = t1 - t2;
            const float disc = 2.0f - diff * diff;
            if (disc >= 0.0f) {
                const float s = (t1 + t2 + std::sqrt(disc)) * 0.5f;
                if (s >= t1 && s >= t2) return s;
            }
            return std::min(t1, t2) + 1.0f;
        }
        if (ok1) return t1 + 1.0f;
        if (ok2) return t2 + 1.0f;
        return inf;
    };

    const float t0 = pairSolve(tL, lOk, tU, uOk);
    const float t1 = pairSolve(tR, rOk, tU, uOk);
    const float t2 = pairSolve(tL, lOk, tD, dOk);
    const float t3 = pairSolve(tR, rOk, tD, dOk);
    return std::min(std::min(t0, t1), std::min(t2, t3));
}

void inpaintTeleaCore(
    int32_t* argb,
    const uint8_t* holeMask,
    const uint8_t* excludeMask,
    int w,
    int h,
    int radius
) {
    const int size = w * h;
    if (w <= 0 || h <= 0 || size <= 0) return;

    int holeCount = 0;
    for (int i = 0; i < size; ++i) {
        if (holeMask[i]) ++holeCount;
    }
    if (holeCount == 0 || holeCount == size) return;

    const int r = clampInt(radius, 1, 20);
    const bool hasExclude = (excludeMask != nullptr);

    constexpr uint8_t kKnown = 0;
    constexpr uint8_t kBand = 1;
    constexpr uint8_t kInside = 2;
    constexpr uint8_t kExcludedKnown = 3;
    constexpr float kInf = 1e6f;

    std::vector<uint8_t> flags(size);
    std::vector<float> dist(size);
    int excludedCount = 0;
    for (int i = 0; i < size; ++i) {
        if (holeMask[i]) {
            flags[i] = kInside;
            dist[i] = kInf;
        } else if (hasExclude && excludeMask[i]) {
            flags[i] = kExcludedKnown;
            dist[i] = kInf;
            ++excludedCount;
        } else {
            flags[i] = kKnown;
            dist[i] = 0.0f;
        }
    }

    const int maxOffsets = (2 * r + 1) * (2 * r + 1);
    std::vector<int> offDx(maxOffsets);
    std::vector<int> offDy(maxOffsets);
    std::vector<int> offDelta(maxOffsets);
    std::vector<float> offRx(maxOffsets);
    std::vector<float> offRy(maxOffsets);
    std::vector<float> offGeo(maxOffsets);
    const int r2 = r * r;
    int offCount = 0;
    for (int dy = -r; dy <= r; ++dy) {
        const int dyStride = dy * w;
        for (int dx = -r; dx <= r; ++dx) {
            const int d2 = dx * dx + dy * dy;
            if (d2 >= 1 && d2 <= r2) {
                const float d = std::sqrt(static_cast<float>(d2));
                offDx[offCount] = dx;
                offDy[offCount] = dy;
                offDelta[offCount] = dyStride + dx;
                offRx[offCount] = static_cast<float>(-dx);
                offRy[offCount] = static_cast<float>(-dy);
                offGeo[offCount] = 1.0f / (static_cast<float>(d2) * d);
                ++offCount;
            }
        }
    }

    std::vector<int> heapIdx(holeCount);
    std::vector<int> heapPos(size, -1);

    // Compact lazy per-KNOWN-pixel gradient cache with in-place slot reuse:
    //  0 = uncomputed/no slot, 1 = valid zero/gated gradient,
    //  >= 2 = valid cached slot (val - 2),
    //  < 0  = invalidated reusable slot ((-val) - 2)
    std::vector<int> gradSlot(size, 0);
    int gradCap = std::min(size, std::max(256, holeCount * 2));
    int gradLen = 0;
    struct GradEntry {
        float rx, gx, bx, ry, gy, by;
    };
    std::vector<GradEntry> grads(gradCap);

    const int w2 = w * 2;
    const int wM1 = w - 1;
    const int wM2 = w - 2;
    const int hM1 = h - 1;
    const int hM2 = h - 2;
    const int wMR = w - r;
    const int hMR = h - r;
    const int maxPass = (excludedCount > 0) ? 2 : 1;
    int paintedCount = 0;

    auto siftUp = [&](int n, float key, int& heapSize) {
        int oldPos = heapPos[n];
        int pos = oldPos;
        if (oldPos == -1) {
            pos = heapSize++;
            heapIdx[pos] = n;
            heapPos[n] = pos;
        }
        while (pos > 0) {
            const int parent = (pos - 1) >> 1;
            const int pv = heapIdx[parent];
            if (dist[pv] <= key) break;
            heapIdx[pos] = pv;
            heapPos[pv] = pos;
            heapIdx[parent] = n;
            heapPos[n] = parent;
            pos = parent;
        }
    };

    auto invalidateGrad = [&](int ni) {
        const int s = gradSlot[ni];
        if (s > 1) gradSlot[ni] = -s;
        else if (s == 1) gradSlot[ni] = 0;
    };

    for (int pass = 0; pass < maxPass; ++pass) {
        if (pass == 1) {
            if (paintedCount >= holeCount) break;
            for (int i = 0; i < size; ++i) {
                if (flags[i] == kExcludedKnown) {
                    flags[i] = kKnown;
                    dist[i] = 0.0f;
                }
            }
            std::fill(gradSlot.begin(), gradSlot.end(), 0);
            gradLen = 0;
        }

        int heapSize = 0;

        for (int y = 0; y < h; ++y) {
            const int row = y * w;
            for (int x = 0; x < w; ++x) {
                const int idx = row + x;
                if (flags[idx] != kInside) continue;
                const bool adjKnown =
                    (x > 0 && flags[idx - 1] == kKnown) ||
                    (x < wM1 && flags[idx + 1] == kKnown) ||
                    (y > 0 && flags[idx - w] == kKnown) ||
                    (y < hM1 && flags[idx + w] == kKnown);
                if (adjKnown) {
                    flags[idx] = kBand;
                    const float tSolved = teleaSolveEikonal(flags.data(), dist.data(), w, h, idx, x, y, kKnown, kInf);
                    dist[idx] = tSolved;
                    siftUp(idx, tSolved, heapSize);
                }
            }
        }

        const uint8_t* fData = flags.data();
        const float* dData = dist.data();

        while (heapSize > 0) {
            const int pIdx = heapIdx[0];
            heapPos[pIdx] = -1;
            --heapSize;
            if (heapSize > 0) {
                const int last = heapIdx[heapSize];
                const float lastKey = dData[last];
                int pos = 0;
                const int half = heapSize >> 1;
                while (pos < half) {
                    const int left = (pos << 1) + 1;
                    const int right = left + 1;
                    int child = left;
                    int childIdx = heapIdx[left];
                    float childKey = dData[childIdx];
                    if (right < heapSize) {
                        const int rIdx = heapIdx[right];
                        const float rKey = dData[rIdx];
                        if (rKey < childKey) {
                            child = right;
                            childIdx = rIdx;
                            childKey = rKey;
                        }
                    }
                    if (childKey >= lastKey) break;
                    heapIdx[pos] = childIdx;
                    heapPos[childIdx] = pos;
                    pos = child;
                }
                heapIdx[pos] = last;
                heapPos[last] = pos;
            }

            if (flags[pIdx] == kKnown) continue;
            const int py = pIdx / w;
            const int px = pIdx - py * w;
            const float tp = dist[pIdx];

            float gTx = 0.0f;
            float gTy = 0.0f;
            const bool hasL = px > 0 && fData[pIdx - 1] < kInside;
            const bool hasR = px < wM1 && fData[pIdx + 1] < kInside;
            if (hasL && hasR) gTx = (dData[pIdx + 1] - dData[pIdx - 1]) * 0.5f;
            else if (hasR) gTx = dData[pIdx + 1] - tp;
            else if (hasL) gTx = tp - dData[pIdx - 1];

            const bool hasU = py > 0 && fData[pIdx - w] < kInside;
            const bool hasD = py < hM1 && fData[pIdx + w] < kInside;
            if (hasU && hasD) gTy = (dData[pIdx + w] - dData[pIdx - w]) * 0.5f;
            else if (hasD) gTy = dData[pIdx + w] - tp;
            else if (hasU) gTy = tp - dData[pIdx - w];

            const float gNorm = std::sqrt(gTx * gTx + gTy * gTy);
            const bool hasGradT = gNorm > 1e-6f;
            const float nTx = hasGradT ? (gTx / gNorm) : 0.0f;
            const float nTy = hasGradT ? (gTy / gNorm) : 0.0f;

            float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f, sumW = 0.0f;
            const bool isInterior = (px >= r && px < wMR && py >= r && py < hMR);

            for (int k = 0; k < offCount; ++k) {
                int qx, qy, qIdx;
                if (isInterior) {
                    qIdx = pIdx + offDelta[k];
                    if (fData[qIdx] != kKnown) continue;
                    qx = px + offDx[k];
                    qy = py + offDy[k];
                } else {
                    qx = px + offDx[k];
                    qy = py + offDy[k];
                    if (qx < 0 || qx >= w || qy < 0 || qy >= h) continue;
                    qIdx = pIdx + offDelta[k];
                    if (fData[qIdx] != kKnown) continue;
                }

                const float rx = offRx[k];
                const float ry = offRy[k];
                float dir = 1.0f;
                if (hasGradT) {
                    const float dot = std::fabs(rx * nTx + ry * nTy);
                    dir = dot > 1e-4f ? dot : 1e-4f;
                }
                const float lev = 1.0f / (1.0f + std::fabs(tp - dData[qIdx]));
                const float wt = dir * offGeo[k] * lev;

                const int32_t qCol = argb[qIdx];
                const float baseR = static_cast<float>((qCol >> 16) & 0xFF);
                const float baseG = static_cast<float>((qCol >> 8) & 0xFF);
                const float baseB = static_cast<float>(qCol & 0xFF);

                int slotCode = gradSlot[qIdx];
                if (slotCode <= 0) {
                    const int reusableSlot = (slotCode < 0) ? ((-slotCode) - 2) : -1;
                    const bool hasL1 = qx > 0 && fData[qIdx - 1] == kKnown;
                    const bool hasR1 = qx < wM1 && fData[qIdx + 1] == kKnown;
                    const bool hasU1 = qy > 0 && fData[qIdx - w] == kKnown;
                    const bool hasD1 = qy < hM1 && fData[qIdx + w] == kKnown;
                    const bool hasCx = hasL1 && hasR1;
                    const bool hasCy = hasU1 && hasD1;
                    const bool hasBx = !hasCx && hasL1 && qx > 1 && fData[qIdx - 2] == kKnown;
                    const bool hasFx = !hasCx && hasR1 && qx < wM2 && fData[qIdx + 2] == kKnown;
                    const bool hasBy = !hasCy && hasU1 && qy > 1 && fData[qIdx - w2] == kKnown;
                    const bool hasFy = !hasCy && hasD1 && qy < hM2 && fData[qIdx + w2] == kKnown;

                    auto setZeroSlot = [&]() -> int {
                        if (reusableSlot >= 0) {
                            grads[reusableSlot] = {0.f, 0.f, 0.f, 0.f, 0.f, 0.f};
                            return reusableSlot + 2;
                        }
                        return 1;
                    };

                    if (hasCx || hasBx || hasFx || hasCy || hasBy || hasFy) {
                        float gRx = 0.f, gGx = 0.f, gBx = 0.f, lapMax = 0.f;
                        if (hasCx) {
                            const int32_t qL = argb[qIdx - 1], qR = argb[qIdx + 1];
                            const float lR = static_cast<float>((qL >> 16) & 0xFF);
                            const float lG = static_cast<float>((qL >> 8) & 0xFF);
                            const float lB = static_cast<float>(qL & 0xFF);
                            const float rR = static_cast<float>((qR >> 16) & 0xFF);
                            const float rG = static_cast<float>((qR >> 8) & 0xFF);
                            const float rB = static_cast<float>(qR & 0xFF);
                            gRx = (rR - lR) * 0.5f;
                            gGx = (rG - lG) * 0.5f;
                            gBx = (rB - lB) * 0.5f;
                            lapMax = std::max(std::fabs(2.f * baseR - lR - rR),
                                     std::max(std::fabs(2.f * baseG - lG - rG),
                                              std::fabs(2.f * baseB - lB - rB)));
                        } else if (hasBx) {
                            const int32_t qL = argb[qIdx - 1], qL2 = argb[qIdx - 2];
                            const float lR = static_cast<float>((qL >> 16) & 0xFF);
                            const float lG = static_cast<float>((qL >> 8) & 0xFF);
                            const float lB = static_cast<float>(qL & 0xFF);
                            const float l2R = static_cast<float>((qL2 >> 16) & 0xFF);
                            const float l2G = static_cast<float>((qL2 >> 8) & 0xFF);
                            const float l2B = static_cast<float>(qL2 & 0xFF);
                            gRx = baseR - lR; gGx = baseG - lG; gBx = baseB - lB;
                            lapMax = std::max(std::fabs(baseR - 2.f * lR + l2R),
                                     std::max(std::fabs(baseG - 2.f * lG + l2G),
                                              std::fabs(baseB - 2.f * lB + l2B)));
                        } else if (hasFx) {
                            const int32_t qR = argb[qIdx + 1], qR2 = argb[qIdx + 2];
                            const float rR = static_cast<float>((qR >> 16) & 0xFF);
                            const float rG = static_cast<float>((qR >> 8) & 0xFF);
                            const float rB = static_cast<float>(qR & 0xFF);
                            const float r2R = static_cast<float>((qR2 >> 16) & 0xFF);
                            const float r2G = static_cast<float>((qR2 >> 8) & 0xFF);
                            const float r2B = static_cast<float>(qR2 & 0xFF);
                            gRx = rR - baseR; gGx = rG - baseG; gBx = rB - baseB;
                            lapMax = std::max(std::fabs(r2R - 2.f * rR + baseR),
                                     std::max(std::fabs(r2G - 2.f * rG + baseG),
                                              std::fabs(r2B - 2.f * rB + baseB)));
                        }

                        float gRy = 0.f, gGy = 0.f, gBy = 0.f;
                        if (hasCy) {
                            const int32_t qU = argb[qIdx - w], qD = argb[qIdx + w];
                            const float uR = static_cast<float>((qU >> 16) & 0xFF);
                            const float uG = static_cast<float>((qU >> 8) & 0xFF);
                            const float uB = static_cast<float>(qU & 0xFF);
                            const float dR = static_cast<float>((qD >> 16) & 0xFF);
                            const float dG = static_cast<float>((qD >> 8) & 0xFF);
                            const float dB = static_cast<float>(qD & 0xFF);
                            gRy = (dR - uR) * 0.5f;
                            gGy = (dG - uG) * 0.5f;
                            gBy = (dB - uB) * 0.5f;
                            lapMax = std::max(lapMax,
                                     std::max(std::fabs(2.f * baseR - uR - dR),
                                     std::max(std::fabs(2.f * baseG - uG - dG),
                                              std::fabs(2.f * baseB - uB - dB))));
                        } else if (hasBy) {
                            const int32_t qU = argb[qIdx - w], qU2 = argb[qIdx - w2];
                            const float uR = static_cast<float>((qU >> 16) & 0xFF);
                            const float uG = static_cast<float>((qU >> 8) & 0xFF);
                            const float uB = static_cast<float>(qU & 0xFF);
                            const float u2R = static_cast<float>((qU2 >> 16) & 0xFF);
                            const float u2G = static_cast<float>((qU2 >> 8) & 0xFF);
                            const float u2B = static_cast<float>(qU2 & 0xFF);
                            gRy = baseR - uR; gGy = baseG - uG; gBy = baseB - uB;
                            lapMax = std::max(lapMax,
                                     std::max(std::fabs(baseR - 2.f * uR + u2R),
                                     std::max(std::fabs(baseG - 2.f * uG + u2G),
                                              std::fabs(baseB - 2.f * uB + u2B))));
                        } else if (hasFy) {
                            const int32_t qD = argb[qIdx + w], qD2 = argb[qIdx + w2];
                            const float dR = static_cast<float>((qD >> 16) & 0xFF);
                            const float dG = static_cast<float>((qD >> 8) & 0xFF);
                            const float dB = static_cast<float>(qD & 0xFF);
                            const float d2R = static_cast<float>((qD2 >> 16) & 0xFF);
                            const float d2G = static_cast<float>((qD2 >> 8) & 0xFF);
                            const float d2B = static_cast<float>(qD2 & 0xFF);
                            gRy = dR - baseR; gGy = dG - baseG; gBy = dB - baseB;
                            lapMax = std::max(lapMax,
                                     std::max(std::fabs(d2R - 2.f * dR + baseR),
                                     std::max(std::fabs(d2G - 2.f * dG + baseG),
                                              std::fabs(d2B - 2.f * dB + baseB))));
                        }

                        const float maxG = std::max(std::max(std::fabs(gRx), std::fabs(gRy)),
                                           std::max(std::max(std::fabs(gGx), std::fabs(gGy)),
                                                    std::max(std::fabs(gBx), std::fabs(gBy))));
                        if (maxG < 14.f && lapMax < 8.f) {
                            const float gScale = (maxG <= 6.f) ? 1.f : (14.f - maxG) / 8.f;
                            const float lScale = (lapMax <= 3.f) ? 1.f : (8.f - lapMax) / 5.f;
                            const float gradScale = gScale * lScale;
                            const float qChroma = std::max(baseR, std::max(baseG, baseB)) -
                                                  std::min(baseR, std::min(baseG, baseB));
                            if (qChroma <= 20.f) {
                                const float spreadX = std::max(std::fabs(gRx - gGx),
                                                      std::max(std::fabs(gGx - gBx), std::fabs(gRx - gBx)));
                                const float spreadY = std::max(std::fabs(gRy - gGy),
                                                      std::max(std::fabs(gGy - gBy), std::fabs(gRy - gBy)));
                                if (spreadX <= 2.f) {
                                    const float glx = (77.f * gRx + 150.f * gGx + 29.f * gBx) / 256.f;
                                    gRx = glx; gGx = glx; gBx = glx;
                                }
                                if (spreadY <= 2.f) {
                                    const float gly = (77.f * gRy + 150.f * gGy + 29.f * gBy) / 256.f;
                                    gRy = gly; gGy = gly; gBy = gly;
                                }
                            }
                            if (gRx == 0.f && gGx == 0.f && gBx == 0.f &&
                                gRy == 0.f && gGy == 0.f && gBy == 0.f) {
                                slotCode = setZeroSlot();
                            } else {
                                int sIdx = reusableSlot;
                                if (sIdx < 0) {
                                    if (gradLen == gradCap) {
                                        const int newCap = std::min(size, std::max(gradCap + 1, gradCap << 1));
                                        grads.resize(newCap);
                                        gradCap = newCap;
                                    }
                                    sIdx = gradLen++;
                                }
                                grads[sIdx] = {
                                    gRx * gradScale, gGx * gradScale, gBx * gradScale,
                                    gRy * gradScale, gGy * gradScale, gBy * gradScale
                                };
                                slotCode = sIdx + 2;
                            }
                        } else {
                            slotCode = setZeroSlot();
                        }
                    } else {
                        slotCode = setZeroSlot();
                    }
                    gradSlot[qIdx] = slotCode;
                }

                if (slotCode >= 2) {
                    const GradEntry& g = grads[slotCode - 2];
                    const float qr = clampFloat(baseR + g.rx * rx + g.ry * ry, 0.f, 255.f);
                    const float qg = clampFloat(baseG + g.gx * rx + g.gy * ry, 0.f, 255.f);
                    const float qb = clampFloat(baseB + g.bx * rx + g.by * ry, 0.f, 255.f);
                    sumR += wt * qr;
                    sumG += wt * qg;
                    sumB += wt * qb;
                } else {
                    sumR += wt * baseR;
                    sumG += wt * baseG;
                    sumB += wt * baseB;
                }
                sumW += wt;
            }

            if (sumW > 1e-8f) {
                const float invW = 1.f / sumW;
                const int32_t outR = clampInt(roundToInt(sumR * invW), 0, 255);
                const int32_t outG = clampInt(roundToInt(sumG * invW), 0, 255);
                const int32_t outB = clampInt(roundToInt(sumB * invW), 0, 255);
                argb[pIdx] = static_cast<int32_t>(0xFF000000u) | (outR << 16) | (outG << 8) | outB;
            } else {
                if (px > 0 && flags[pIdx - 1] == kKnown) argb[pIdx] = argb[pIdx - 1];
                else if (px < wM1 && flags[pIdx + 1] == kKnown) argb[pIdx] = argb[pIdx + 1];
                else if (py > 0 && flags[pIdx - w] == kKnown) argb[pIdx] = argb[pIdx - w];
                else if (py < hM1 && flags[pIdx + w] == kKnown) argb[pIdx] = argb[pIdx + w];
            }

            flags[pIdx] = kKnown;
            ++paintedCount;

            invalidateGrad(pIdx);
            if (px > 0) invalidateGrad(pIdx - 1);
            if (px > 1) invalidateGrad(pIdx - 2);
            if (px < wM1) invalidateGrad(pIdx + 1);
            if (px < wM2) invalidateGrad(pIdx + 2);
            if (py > 0) invalidateGrad(pIdx - w);
            if (py > 1) invalidateGrad(pIdx - w2);
            if (py < hM1) invalidateGrad(pIdx + w);
            if (py < hM2) invalidateGrad(pIdx + w2);

            auto updateNeighbor = [&](int n, int nx, int ny) {
                const uint8_t fn = flags[n];
                if (fn == kInside || fn == kBand) {
                    if (fn == kInside) flags[n] = kBand;
                    const float tNew = teleaSolveEikonal(flags.data(), dist.data(), w, h, n, nx, ny, kKnown, kInf);
                    if (tNew < dist[n] || heapPos[n] == -1) {
                        if (tNew < dist[n]) dist[n] = tNew;
                        siftUp(n, dist[n], heapSize);
                    }
                }
            };
            if (px > 0) updateNeighbor(pIdx - 1, px - 1, py);
            if (px < wM1) updateNeighbor(pIdx + 1, px + 1, py);
            if (py > 0) updateNeighbor(pIdx - w, px, py - 1);
            if (py < hM1) updateNeighbor(pIdx + w, px, py + 1);
        }
    }
}

void dilateSquareCore(const uint8_t* src, uint8_t* dst, int w, int h, int radius) {
    const int size = w * h;
    if (radius <= 0 || w <= 0 || h <= 0) {
        std::memcpy(dst, src, size);
        return;
    }
    std::vector<uint8_t> tmp(size, 0);
    // Horizontal sliding count (O(W*H))
    for (int y = 0; y < h; ++y) {
        const uint8_t* sRow = src + y * w;
        uint8_t* tRow = tmp.data() + y * w;
        int sum = 0;
        const int initEnd = std::min(w - 1, radius);
        for (int x = 0; x <= initEnd; ++x) sum += (sRow[x] != 0);
        for (int x = 0; x < w; ++x) {
            tRow[x] = (sum > 0) ? 1 : 0;
            const int rem = x - radius;
            const int add = x + radius + 1;
            if (rem >= 0) sum -= (sRow[rem] != 0);
            if (add < w) sum += (sRow[add] != 0);
        }
    }
    // Vertical sliding count (O(W*H))
    for (int x = 0; x < w; ++x) {
        int sum = 0;
        const int initEnd = std::min(h - 1, radius);
        for (int y = 0; y <= initEnd; ++y) sum += tmp[y * w + x];
        for (int y = 0; y < h; ++y) {
            dst[y * w + x] = (sum > 0) ? 1 : 0;
            const int rem = y - radius;
            const int add = y + radius + 1;
            if (rem >= 0) sum -= tmp[rem * w + x];
            if (add < h) sum += tmp[add * w + x];
        }
    }
}

void erodeSquareCore(const uint8_t* src, uint8_t* dst, int w, int h, int radius) {
    const int size = w * h;
    if (radius <= 0 || w <= 0 || h <= 0) {
        std::memcpy(dst, src, size);
        return;
    }
    std::vector<uint8_t> tmp(size, 0);
    const int fullSpan = 2 * radius + 1;
    // Horizontal pass (out-of-bounds treated as false)
    for (int y = 0; y < h; ++y) {
        const uint8_t* sRow = src + y * w;
        uint8_t* tRow = tmp.data() + y * w;
        int sum = 0;
        const int initEnd = std::min(w - 1, radius);
        for (int x = 0; x <= initEnd; ++x) sum += (sRow[x] != 0);
        for (int x = 0; x < w; ++x) {
            tRow[x] = (sum == fullSpan) ? 1 : 0;
            const int rem = x - radius;
            const int add = x + radius + 1;
            if (rem >= 0) sum -= (sRow[rem] != 0);
            if (add < w) sum += (sRow[add] != 0);
        }
    }
    // Vertical pass
    for (int x = 0; x < w; ++x) {
        int sum = 0;
        const int initEnd = std::min(h - 1, radius);
        for (int y = 0; y <= initEnd; ++y) sum += tmp[y * w + x];
        for (int y = 0; y < h; ++y) {
            dst[y * w + x] = (sum == fullSpan) ? 1 : 0;
            const int rem = y - radius;
            const int add = y + radius + 1;
            if (rem >= 0) sum -= tmp[rem * w + x];
            if (add < h) sum += tmp[add * w + x];
        }
    }
}

void dilateWithBarrierCore(
    const uint8_t* seed,
    const uint8_t* barrier,
    uint8_t* out,
    int w, int h, int radius
) {
    const int size = w * h;
    if (size <= 0) return;
    if (barrier == nullptr) {
        dilateSquareCore(seed, out, w, h, radius);
        return;
    }
    std::vector<int> q(size);
    int head = 0, tail = 0;
    for (int i = 0; i < size; ++i) {
        if (seed[i] && !barrier[i]) {
            out[i] = 1;
            q[tail++] = i;
        } else {
            out[i] = 0;
        }
    }
    if (radius <= 0 || tail == 0) return;
    for (int step = 0; step < radius && head < tail; ++step) {
        const int levelEnd = tail;
        const bool rec = (step + 1 < radius);
        while (head < levelEnd) {
            const int idx = q[head++];
            const int cy = idx / w;
            const int cx = idx - cy * w;
            const int yLo = cy > 0 ? cy - 1 : 0;
            const int yHi = cy < h - 1 ? cy + 1 : h - 1;
            const int xLo = cx > 0 ? cx - 1 : 0;
            const int xHi = cx < w - 1 ? cx + 1 : w - 1;
            for (int ny = yLo; ny <= yHi; ++ny) {
                const int nRow = ny * w;
                for (int nx = xLo; nx <= xHi; ++nx) {
                    const int nIdx = nRow + nx;
                    if (out[nIdx] || barrier[nIdx]) continue;
                    out[nIdx] = 1;
                    if (rec) q[tail++] = nIdx;
                }
            }
        }
    }
}

void expandWhiteHaloCore(
    const uint8_t* baseMask,
    const int32_t* argb,
    const uint8_t* barrier,
    uint8_t* out,
    int w, int h,
    int lumaThreshold,
    int maxSteps,
    int extraMargin
) {
    const int size = w * h;
    if (size <= 0) return;
    std::vector<uint8_t> cur(size, 0);
    std::vector<int> q;
    if (maxSteps > 0) q.reserve(std::min(size, 4096));
    int head = 0;
    for (int i = 0; i < size; ++i) {
        if (baseMask[i] && (barrier == nullptr || !barrier[i])) {
            cur[i] = 1;
            if (maxSteps > 0) q.push_back(i);
        }
    }
    if (maxSteps > 0 && !q.empty()) {
        const int thr256 = lumaThreshold << 8;
        for (int step = 0; step < maxSteps && head < static_cast<int>(q.size()); ++step) {
            const int levelEnd = static_cast<int>(q.size());
            const bool rec = (step + 1 < maxSteps);
            while (head < levelEnd) {
                const int pIdx = q[head++];
                const int cy = pIdx / w;
                const int cx = pIdx - cy * w;
                const int yLo = cy > 0 ? cy - 1 : 0;
                const int yHi = cy < h - 1 ? cy + 1 : h - 1;
                const int xLo = cx > 0 ? cx - 1 : 0;
                const int xHi = cx < w - 1 ? cx + 1 : w - 1;
                for (int ny = yLo; ny <= yHi; ++ny) {
                    const int nRow = ny * w;
                    for (int nx = xLo; nx <= xHi; ++nx) {
                        const int nIdx = nRow + nx;
                        if (cur[nIdx]) continue;
                        if (barrier != nullptr && barrier[nIdx]) continue;
                        const int32_t px = argb[nIdx];
                        const int luma256 = 77 * ((px >> 16) & 0xFF) +
                                            150 * ((px >> 8) & 0xFF) +
                                            29 * (px & 0xFF);
                        if (luma256 >= thr256) {
                            cur[nIdx] = 1;
                            if (rec) q.push_back(nIdx);
                        }
                    }
                }
            }
        }
    }
    if (extraMargin > 0) {
        dilateWithBarrierCore(cur.data(), barrier, out, w, h, extraMargin);
    } else {
        std::memcpy(out, cur.data(), size);
    }
}

inline int featherSumAt(const uint8_t* mask, int w, int h, int x, int y) {
    const int y0 = y > 0 ? y - 1 : 0;
    const int y2 = y < h - 1 ? y + 1 : h - 1;
    const int x0 = x > 0 ? x - 1 : 0;
    const int x2 = x < w - 1 ? x + 1 : w - 1;
    int sum = 0;
    for (int ny = y0; ny <= y2; ++ny) {
        const uint8_t* r = mask + ny * w;
        for (int nx = x0; nx <= x2; ++nx) {
            if (r[nx]) ++sum;
        }
    }
    return sum;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeInpaintTeleaInPlace(
    JNIEnv* env, jclass,
    jintArray argbPixels, jbooleanArray holeMask,
    jint w, jint h, jint radius, jbooleanArray excludeSampleMask
) {
    const int size = w * h;
    if (w <= 0 || h <= 0 || size <= 0) return;
    auto* px = static_cast<jint*>(env->GetPrimitiveArrayCritical(argbPixels, nullptr));
    auto* hm = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(holeMask, nullptr));
    jboolean* ex = excludeSampleMask
        ? static_cast<jboolean*>(env->GetPrimitiveArrayCritical(excludeSampleMask, nullptr))
        : nullptr;
    if (px && hm) {
        inpaintTeleaCore(
            reinterpret_cast<int32_t*>(px),
            reinterpret_cast<const uint8_t*>(hm),
            reinterpret_cast<const uint8_t*>(ex),
            w, h, radius
        );
    }
    if (ex) env->ReleasePrimitiveArrayCritical(excludeSampleMask, ex, JNI_ABORT);
    if (hm) env->ReleasePrimitiveArrayCritical(holeMask, hm, JNI_ABORT);
    if (px) env->ReleasePrimitiveArrayCritical(argbPixels, px, 0);
}

JNIEXPORT jbooleanArray JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeDilateSquare(
    JNIEnv* env, jclass,
    jbooleanArray mask, jint w, jint h, jint radius
) {
    const int size = w * h;
    jbooleanArray outArr = env->NewBooleanArray(size > 0 ? size : 0);
    if (!outArr || size <= 0) return outArr;
    auto* src = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(mask, nullptr));
    auto* dst = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (src && dst) {
        dilateSquareCore(reinterpret_cast<const uint8_t*>(src), reinterpret_cast<uint8_t*>(dst), w, h, radius);
    }
    if (dst) env->ReleasePrimitiveArrayCritical(outArr, dst, 0);
    if (src) env->ReleasePrimitiveArrayCritical(mask, src, JNI_ABORT);
    return outArr;
}

JNIEXPORT jbooleanArray JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeErodeSquare(
    JNIEnv* env, jclass,
    jbooleanArray mask, jint w, jint h, jint radius
) {
    const int size = w * h;
    jbooleanArray outArr = env->NewBooleanArray(size > 0 ? size : 0);
    if (!outArr || size <= 0) return outArr;
    auto* src = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(mask, nullptr));
    auto* dst = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (src && dst) {
        erodeSquareCore(reinterpret_cast<const uint8_t*>(src), reinterpret_cast<uint8_t*>(dst), w, h, radius);
    }
    if (dst) env->ReleasePrimitiveArrayCritical(outArr, dst, 0);
    if (src) env->ReleasePrimitiveArrayCritical(mask, src, JNI_ABORT);
    return outArr;
}

JNIEXPORT jbooleanArray JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeDilateWithBarrier(
    JNIEnv* env, jclass,
    jbooleanArray seed, jbooleanArray barrier, jint w, jint h, jint radius
) {
    const int size = w * h;
    jbooleanArray outArr = env->NewBooleanArray(size > 0 ? size : 0);
    if (!outArr || size <= 0) return outArr;
    auto* s = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(seed, nullptr));
    jboolean* b = barrier ? static_cast<jboolean*>(env->GetPrimitiveArrayCritical(barrier, nullptr)) : nullptr;
    auto* d = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (s && d) {
        dilateWithBarrierCore(
            reinterpret_cast<const uint8_t*>(s),
            reinterpret_cast<const uint8_t*>(b),
            reinterpret_cast<uint8_t*>(d),
            w, h, radius
        );
    }
    if (d) env->ReleasePrimitiveArrayCritical(outArr, d, 0);
    if (b) env->ReleasePrimitiveArrayCritical(barrier, b, JNI_ABORT);
    if (s) env->ReleasePrimitiveArrayCritical(seed, s, JNI_ABORT);
    return outArr;
}

JNIEXPORT jbooleanArray JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeExpandWhiteHalo(
    JNIEnv* env, jclass,
    jbooleanArray baseMask, jintArray argbPixels, jint w, jint h,
    jint lumaThreshold, jint maxSteps, jint extraMargin, jbooleanArray barrierMask
) {
    const int size = w * h;
    jbooleanArray outArr = env->NewBooleanArray(size > 0 ? size : 0);
    if (!outArr || size <= 0) return outArr;
    auto* bm = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(baseMask, nullptr));
    auto* px = static_cast<jint*>(env->GetPrimitiveArrayCritical(argbPixels, nullptr));
    jboolean* br = barrierMask ? static_cast<jboolean*>(env->GetPrimitiveArrayCritical(barrierMask, nullptr)) : nullptr;
    auto* dst = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (bm && px && dst) {
        expandWhiteHaloCore(
            reinterpret_cast<const uint8_t*>(bm),
            reinterpret_cast<const int32_t*>(px),
            reinterpret_cast<const uint8_t*>(br),
            reinterpret_cast<uint8_t*>(dst),
            w, h, lumaThreshold, maxSteps, extraMargin
        );
    }
    if (dst) env->ReleasePrimitiveArrayCritical(outArr, dst, 0);
    if (br) env->ReleasePrimitiveArrayCritical(barrierMask, br, JNI_ABORT);
    if (px) env->ReleasePrimitiveArrayCritical(argbPixels, px, JNI_ABORT);
    if (bm) env->ReleasePrimitiveArrayCritical(baseMask, bm, JNI_ABORT);
    return outArr;
}

JNIEXPORT jfloatArray JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeComputeInnerFeatherAlpha(
    JNIEnv* env, jclass,
    jbooleanArray ownMask, jint w, jint h
) {
    const int size = w * h;
    jfloatArray outArr = env->NewFloatArray(size > 0 ? size : 0);
    if (!outArr || size <= 0) return outArr;
    auto* mPtr = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(ownMask, nullptr));
    auto* aPtr = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (mPtr && aPtr) {
        const auto* m = reinterpret_cast<const uint8_t*>(mPtr);
        for (int y = 0; y < h; ++y) {
            const int row = y * w;
            if (y > 0 && y < h - 1) {
                const uint8_t* up = m + row - w;
                const uint8_t* cr = m + row;
                const uint8_t* dn = m + row + w;
                aPtr[row] = cr[0] ? kFeatherLut[featherSumAt(m, w, h, 0, y)] : 0.f;
                for (int x = 1; x < w - 1; ++x) {
                    if (!cr[x]) { aPtr[row + x] = 0.f; continue; }
                    const int sum = (up[x - 1] != 0) + (up[x] != 0) + (up[x + 1] != 0) +
                                    (cr[x - 1] != 0) + 1 + (cr[x + 1] != 0) +
                                    (dn[x - 1] != 0) + (dn[x] != 0) + (dn[x + 1] != 0);
                    aPtr[row + x] = kFeatherLut[sum];
                }
                if (w > 1) aPtr[row + w - 1] = cr[w - 1] ? kFeatherLut[featherSumAt(m, w, h, w - 1, y)] : 0.f;
            } else {
                for (int x = 0; x < w; ++x) {
                    aPtr[row + x] = m[row + x] ? kFeatherLut[featherSumAt(m, w, h, x, y)] : 0.f;
                }
            }
        }
    }
    if (aPtr) env->ReleasePrimitiveArrayCritical(outArr, aPtr, 0);
    if (mPtr) env->ReleasePrimitiveArrayCritical(ownMask, mPtr, JNI_ABORT);
    return outArr;
}

JNIEXPORT jintArray JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeBuildTransparentPatchPixels(
    JNIEnv* env, jclass,
    jintArray sourceArgb, jbooleanArray textMask, jint w, jint h
) {
    const int size = w * h;
    jintArray outArr = env->NewIntArray(size > 0 ? size : 0);
    if (!outArr || size <= 0) return outArr;
    auto* src = static_cast<jint*>(env->GetPrimitiveArrayCritical(sourceArgb, nullptr));
    auto* mPtr = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(textMask, nullptr));
    auto* out = static_cast<jint*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (src && mPtr && out) {
        const auto* m = reinterpret_cast<const uint8_t*>(mPtr);
        for (int y = 0; y < h; ++y) {
            const int row = y * w;
            if (y > 0 && y < h - 1) {
                const uint8_t* up = m + row - w;
                const uint8_t* cr = m + row;
                const uint8_t* dn = m + row + w;
                if (cr[0]) {
                    const int ab = clampInt(roundToInt(kFeatherLut[featherSumAt(m, w, h, 0, y)] * 255.f), 0, 255);
                    out[row] = (ab << 24) | (src[row] & 0x00FFFFFF);
                } else out[row] = 0;
                for (int x = 1; x < w - 1; ++x) {
                    const int idx = row + x;
                    if (!cr[x]) { out[idx] = 0; continue; }
                    const int sum = (up[x - 1] != 0) + (up[x] != 0) + (up[x + 1] != 0) +
                                    (cr[x - 1] != 0) + 1 + (cr[x + 1] != 0) +
                                    (dn[x - 1] != 0) + (dn[x] != 0) + (dn[x + 1] != 0);
                    const int ab = (sum >= 6) ? 255 : clampInt(roundToInt(kFeatherLut[sum] * 255.f), 0, 255);
                    out[idx] = (ab << 24) | (src[idx] & 0x00FFFFFF);
                }
                if (w > 1) {
                    const int idx = row + w - 1;
                    if (cr[w - 1]) {
                        const int ab = clampInt(roundToInt(kFeatherLut[featherSumAt(m, w, h, w - 1, y)] * 255.f), 0, 255);
                        out[idx] = (ab << 24) | (src[idx] & 0x00FFFFFF);
                    } else out[idx] = 0;
                }
            } else {
                for (int x = 0; x < w; ++x) {
                    const int idx = row + x;
                    if (m[idx]) {
                        const int ab = clampInt(roundToInt(kFeatherLut[featherSumAt(m, w, h, x, y)] * 255.f), 0, 255);
                        out[idx] = (ab << 24) | (src[idx] & 0x00FFFFFF);
                    } else out[idx] = 0;
                }
            }
        }
    }
    if (out) env->ReleasePrimitiveArrayCritical(outArr, out, 0);
    if (mPtr) env->ReleasePrimitiveArrayCritical(textMask, mPtr, JNI_ABORT);
    if (src) env->ReleasePrimitiveArrayCritical(sourceArgb, src, JNI_ABORT);
    return outArr;
}

JNIEXPORT void JNICALL
Java_com_mangatranslator_inpaint_InpaintNative_nativeCompositeInnerFeathered(
    JNIEnv* env, jclass,
    jintArray dstArgb, jintArray srcRgb, jbooleanArray ownMask, jint w, jint h
) {
    const int size = w * h;
    if (size <= 0) return;
    auto* dst = static_cast<jint*>(env->GetPrimitiveArrayCritical(dstArgb, nullptr));
    auto* src = static_cast<jint*>(env->GetPrimitiveArrayCritical(srcRgb, nullptr));
    auto* mPtr = static_cast<jboolean*>(env->GetPrimitiveArrayCritical(ownMask, nullptr));
    if (dst && src && mPtr) {
        const auto* m = reinterpret_cast<const uint8_t*>(mPtr);
        for (int y = 0; y < h; ++y) {
            const int row = y * w;
            for (int x = 0; x < w; ++x) {
                const int idx = row + x;
                if (!m[idx]) continue;
                const float a = kFeatherLut[featherSumAt(m, w, h, x, y)];
                if (a <= 0.f) continue;
                if (a >= 0.999f) {
                    dst[idx] = static_cast<int32_t>(0xFF000000u) | (src[idx] & 0x00FFFFFF);
                } else {
                    const float inv = 1.f - a;
                    const int32_t s = src[idx], d = dst[idx];
                    const int32_t r = clampInt(roundToInt(((s >> 16) & 0xFF) * a + ((d >> 16) & 0xFF) * inv), 0, 255);
                    const int32_t g = clampInt(roundToInt(((s >> 8) & 0xFF) * a + ((d >> 8) & 0xFF) * inv), 0, 255);
                    const int32_t b = clampInt(roundToInt((s & 0xFF) * a + (d & 0xFF) * inv), 0, 255);
                    dst[idx] = static_cast<int32_t>(0xFF000000u) | (r << 16) | (g << 8) | b;
                }
            }
        }
    }
    if (mPtr) env->ReleasePrimitiveArrayCritical(ownMask, mPtr, JNI_ABORT);
    if (src) env->ReleasePrimitiveArrayCritical(srcRgb, src, JNI_ABORT);
    if (dst) env->ReleasePrimitiveArrayCritical(dstArgb, dst, 0);
}

}  // extern "C"
