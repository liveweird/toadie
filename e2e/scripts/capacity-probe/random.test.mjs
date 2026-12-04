import assert from 'node:assert/strict'
import test from 'node:test'
import { createRandom, hash01 } from './random.mjs'

const draw = (random, count = 20) => Array.from({ length: count }, () => random.next())

test('the same seed gives the same stream and another seed a different one', () => {
  assert.deepEqual(draw(createRandom('a')), draw(createRandom('a')))
  assert.notDeepEqual(draw(createRandom('a')), draw(createRandom('b')))
  assert.deepEqual(draw(createRandom(7)), draw(createRandom('7')))
})

test('the stream is uniform enough and stays in [0, 1)', () => {
  const random = createRandom('uniform')
  const buckets = new Array(10).fill(0)
  for (let index = 0; index < 20_000; index += 1) {
    const value = random.next()
    assert.ok(value >= 0 && value < 1)
    buckets[Math.floor(value * 10)] += 1
  }
  for (const count of buckets) assert.ok(count > 1_700 && count < 2_300, String(buckets))
})

test('fork gives independent, reproducible sub-streams', () => {
  const first = createRandom('s')
  const forked = first.fork('x')
  first.next()
  assert.deepEqual(draw(forked), draw(createRandom('s').fork('x')))
  assert.notDeepEqual(draw(createRandom('s').fork('x')), draw(createRandom('s').fork('y')))
})

test('int, range, chance, pick and shuffle respect their bounds', () => {
  const random = createRandom('bounds')
  for (let index = 0; index < 500; index += 1) {
    assert.ok(random.int(5) >= 0 && random.int(5) < 5)
    const ranged = random.range(3, 6)
    assert.ok(ranged >= 3 && ranged <= 6 && Number.isInteger(ranged))
  }
  assert.equal(random.chance(0), false)
  assert.equal(random.chance(1), true)
  assert.ok(['a', 'b'].includes(random.pick(['a', 'b'])))
  const items = Array.from({ length: 50 }, (_, index) => index)
  const shuffled = random.shuffle([...items])
  assert.deepEqual([...shuffled].sort((a, b) => a - b), items)
  assert.notDeepEqual(shuffled, items)
})

test('weighted follows the weights, zipf is heavy at rank 0, geometric has the asked mean', () => {
  const random = createRandom('shape')
  const counts = { a: 0, b: 0 }
  for (let index = 0; index < 10_000; index += 1) counts[random.weighted({ a: 3, b: 1 })] += 1
  assert.ok(counts.a > 7_200 && counts.a < 7_800, JSON.stringify(counts))

  const ranks = new Array(50).fill(0)
  for (let index = 0; index < 20_000; index += 1) ranks[random.zipf(50, 1)] += 1
  assert.ok(ranks[0] > ranks[1] && ranks[1] > ranks[9] && ranks[9] > ranks[49])
  assert.ok(ranks[0] / ranks[9] > 7 && ranks[0] / ranks[9] < 13)

  let total = 0
  let max = 0
  for (let index = 0; index < 20_000; index += 1) {
    const value = random.geometric(2, 12)
    total += value
    max = Math.max(max, value)
  }
  assert.ok(max <= 12)
  assert.ok(total / 20_000 > 1.6 && total / 20_000 < 2.2, String(total / 20_000))
  assert.equal(random.geometric(0), 0)
})

test('hash01 is stable and spread over [0, 1)', () => {
  assert.equal(hash01('x'), hash01('x'))
  assert.notEqual(hash01('x'), hash01('y'))
  let below = 0
  for (let index = 0; index < 4_000; index += 1) if (hash01(`k${index}`) < 0.25) below += 1
  assert.ok(below > 850 && below < 1_150, String(below))
})
