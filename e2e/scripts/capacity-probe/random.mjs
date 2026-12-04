// Seeded randomness for the capacity probe's ontology generator. No Math.random and no clock
// anywhere: the same string seed always yields the same stream, so a generated org is
// reproducible byte for byte (the manifest records the digest).

/** cyrb128-style string hash -> four 32-bit words. */
function hashSeed(text) {
  let h1 = 1779033703
  let h2 = 3144134277
  let h3 = 1013904242
  let h4 = 2773480762
  for (let index = 0; index < text.length; index += 1) {
    const code = text.charCodeAt(index)
    h1 = h2 ^ Math.imul(h1 ^ code, 597399067)
    h2 = h3 ^ Math.imul(h2 ^ code, 2869860233)
    h3 = h4 ^ Math.imul(h3 ^ code, 951274213)
    h4 = h1 ^ Math.imul(h4 ^ code, 2716044179)
  }
  h1 = Math.imul(h3 ^ (h1 >>> 18), 597399067)
  h2 = Math.imul(h4 ^ (h2 >>> 22), 2869860233)
  h3 = Math.imul(h1 ^ (h3 >>> 17), 951274213)
  h4 = Math.imul(h2 ^ (h4 >>> 19), 2716044179)
  return [(h1 ^ h2 ^ h3 ^ h4) >>> 0, (h2 ^ h1) >>> 0, (h3 ^ h1) >>> 0, (h4 ^ h1) >>> 0]
}

/** One 32-bit uniform hash of a string, in [0, 1): for seed-free, order-free decisions. */
export function hash01(text) {
  const [a, b] = hashSeed(text)
  return ((a ^ Math.imul(b, 2654435761)) >>> 0) / 4294967296
}

/** The seeded generator: `next()` in [0, 1) plus the helpers below. `fork(label)` is an independent stream. */
export function createRandom(seed) {
  let [a, b, c, d] = hashSeed(String(seed)) // sfc32
  const next = () => {
    a >>>= 0; b >>>= 0; c >>>= 0; d >>>= 0
    const t = (a + b) | 0
    a = b ^ (b >>> 9)
    b = (c + (c << 3)) | 0
    c = (c << 21) | (c >>> 11)
    d = (d + 1) | 0
    const result = (t + d) | 0
    c = (c + result) | 0
    return (result >>> 0) / 4294967296
  }
  for (let warmup = 0; warmup < 12; warmup += 1) next()

  const random = {
    next,
    /** Integer in [0, n). */
    int: (n) => Math.floor(next() * n),
    /** Integer in [low, high] inclusive. */
    range: (low, high) => low + Math.floor(next() * (high - low + 1)),
    chance: (probability) => next() < probability,
    pick: (items) => items[Math.floor(next() * items.length)],
    /** `entries`: [[value, weight], ...] or an object { value: weight }. */
    weighted(entries) {
      const list = Array.isArray(entries) ? entries : Object.entries(entries)
      let total = 0
      for (const [, weight] of list) total += weight
      let point = next() * total
      for (const [value, weight] of list) {
        point -= weight
        if (point < 0) return value
      }
      return list[list.length - 1][0]
    },
    /** A rank in [0, n) drawn with probability proportional to 1 / (rank + 1)^exponent. */
    zipf(n, exponent = 1) {
      return zipfSampler(n, exponent)(next())
    },
    /** A non-negative integer with the given mean (geometric, so a long tail), at most `max`. */
    geometric(mean, max = Number.POSITIVE_INFINITY) {
      if (mean <= 0) return 0
      const p = 1 / (1 + mean)
      const value = Math.floor(Math.log(1 - next()) / Math.log(1 - p))
      return Math.min(max, value)
    },
    /** In-place Fisher-Yates; returns the same array. */
    shuffle(items) {
      for (let index = items.length - 1; index > 0; index -= 1) {
        const other = Math.floor(next() * (index + 1))
        ;[items[index], items[other]] = [items[other], items[index]]
      }
      return items
    },
    /** Independent stream named by `label`: adding draws elsewhere never shifts this one. */
    fork: (label) => createRandom(`${seed}/${label}`),
  }
  return random
}

const zipfCache = new Map()
/**
 * `(u, k) -> rank in [0, k)` with P(rank) ~ 1 / (rank + 1)^exponent, `u` in [0, 1), `k` defaulting
 * to `n`: a prefix of the ranks, so a smaller rung draws from the systems it already has.
 */
export function zipfSampler(n, exponent = 1) {
  const key = `${n}:${exponent}`
  let cumulative = zipfCache.get(key)
  if (!cumulative) {
    cumulative = new Float64Array(n)
    let sum = 0
    for (let rank = 0; rank < n; rank += 1) {
      sum += 1 / (rank + 1) ** exponent
      cumulative[rank] = sum
    }
    if (zipfCache.size > 32) zipfCache.clear()
    zipfCache.set(key, cumulative)
  }
  return (u, k = n) => {
    const point = u * cumulative[Math.max(1, Math.min(k, n)) - 1]
    let low = 0
    let high = Math.max(1, Math.min(k, n)) - 1
    while (low < high) {
      const middle = (low + high) >> 1
      if (cumulative[middle] > point) high = middle
      else low = middle + 1
    }
    return low
  }
}
