import assert from 'node:assert/strict'
import { describe, it } from 'node:test'
import { axisRange, dependencyCount, ENTITY_MATRIX_SCENARIO } from './browser-matrix.mjs'

describe('entity matrix browser capacity scenario', () => {
  it('parses localized count separators from accessible cell labels', () => {
    assert.equal(dependencyCount('Domain 1 (domain-1) → Domain 2 (domain-2): 1 dependency'), 1)
    assert.equal(dependencyCount('Domain 1 (domain-1) → Domain 2 (domain-2): 12,345 dependencies'), 12_345)
    assert.equal(dependencyCount('not a cell'), undefined)
  })

  it('parses axis windows with either supported range separator', () => {
    assert.deepEqual(axisRange('Source rows · 17–32 of 1,234'), { first: 17, last: 32, total: 1_234 })
    assert.deepEqual(axisRange('Target columns · 1-16 of 45'), { first: 1, last: 16, total: 45 })
    assert.equal(axisRange('Source rows'), undefined)
  })

  it('covers every requested matrix interaction', () => {
    assert.equal(ENTITY_MATRIX_SCENARIO.id, 'F12')
    assert.deepEqual(ENTITY_MATRIX_SCENARIO.actions.map(({ name }) => name), [
      'page source rows independently',
      'page target columns independently',
      'disable and restore one relation type',
      'disable and restore descendant relations',
      'hide empty rows and columns',
      'switch workload hierarchy from composition to deployment',
      'measure overlapping domain scopes',
      'open and page a large dependency group',
    ])
  })
})
