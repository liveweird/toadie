// Entity matrix browser capacity scenario. It intentionally uses the generated ontology instead of a
// special fixture: services exercise sparse directed axes, workloads exercise both shipped hierarchies,
// and domains aggregate enough descendant relations for independently paged dependency groups at the
// dense rungs. The caller registers this scenario beside F1-F11 in browser-scenarios.mjs.

import { visible } from './browser.mjs'

const MATRIX_LABEL = 'Entity dependencies'
const BLUEPRINT_LABELS = {
  domain: 'Domain (domain)',
  service: 'Service (service)',
  workload: 'Workload (workload)',
}

const frames = (page) => page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))))

export function dependencyCount(label) {
  const match = /:\s*([\d,]+) dependenc(?:y|ies)$/.exec(label)
  return match ? Number(match[1].replaceAll(',', '')) : undefined
}

export function axisRange(text) {
  const match = /([\d,]+)[–-]([\d,]+) of ([\d,]+)/.exec(text)
  return match ? {
    first: Number(match[1].replaceAll(',', '')),
    last: Number(match[2].replaceAll(',', '')),
    total: Number(match[3].replaceAll(',', '')),
  } : undefined
}

async function axis(page, label, region, headerScope) {
  const navigation = page.getByRole('navigation', { name: label })
  if ((await navigation.count()) === 0) {
    const total = await region.locator(`th[scope="${headerScope}"]`).count()
    return { first: total === 0 ? 0 : 1, last: total, total }
  }
  return axisRange(await navigation.innerText())
}

async function matrixFacts(page) {
  const region = page.getByRole('region', { name: MATRIX_LABEL })
  if ((await region.count()) === 0) {
    const empty = { first: 0, last: 0, total: 0 }
    return { rows: empty, columns: empty, visibleCells: 0, nonEmptyCells: 0, dependencies: 0 }
  }
  const labels = await region.locator('tbody button[aria-label]').evaluateAll((buttons) => (
    buttons.map((button) => button.getAttribute('aria-label') ?? '')
  ))
  const counts = labels.map(dependencyCount).filter((count) => count !== undefined)
  return {
    rows: await axis(page, 'Source rows', region, 'row'),
    columns: await axis(page, 'Target columns', region, 'col'),
    visibleCells: counts.length,
    nonEmptyCells: counts.filter((count) => count > 0).length,
    dependencies: counts.reduce((sum, count) => sum + count, 0),
  }
}

async function selectOption(page, comboboxLabel, optionLabel) {
  const picker = page.getByRole('combobox', { name: comboboxLabel, exact: true })
  const previous = await picker.inputValue()
  await picker.click()
  await page.getByRole('option', { name: optionLabel, exact: true }).click()
  await page.waitForFunction(({ label, before }) => {
    const input = [...document.querySelectorAll('input')].find((candidate) => candidate.getAttribute('aria-label') === label)
    return input instanceof HTMLInputElement && input.value !== before
  }, { label: comboboxLabel, before: previous })
  await visible(page.getByRole('region', { name: MATRIX_LABEL }))
  await frames(page)
}

async function selectBlueprint(page, blueprint) {
  await selectOption(page, 'Blueprint', BLUEPRINT_LABELS[blueprint])
}

async function pageAxis(page, label) {
  const navigation = page.getByRole('navigation', { name: label })
  if ((await navigation.count()) === 0) return { skipped: `${label} has one page` }
  const before = axisRange(await navigation.innerText())
  const next = navigation.getByRole('button', { name: 'Next page' })
  if (!(await next.isEnabled())) return { skipped: `${label} is already on its last page` }
  await next.click()
  await page.waitForFunction(({ name, first }) => {
    const navigation = [...document.querySelectorAll('nav')].find((candidate) => candidate.getAttribute('aria-label') === name)
    const match = /([\d,]+)[–-]/.exec(navigation?.textContent ?? '')
    return match !== null && Number(match[1].replaceAll(',', '')) !== first
  }, { name: label, first: before?.first })
  await frames(page)
  return { before, after: axisRange(await navigation.innerText()) }
}

async function pageAxisToLast(page, label) {
  const navigation = page.getByRole('navigation', { name: label })
  if ((await navigation.count()) === 0) return { moved: false }
  const before = axisRange(await navigation.innerText())
  const last = navigation.getByRole('button', { name: 'Last page' })
  if (!(await last.isEnabled())) return { moved: false, before, after: before }
  await last.click()
  await page.waitForFunction(({ name, first }) => {
    const navigation = [...document.querySelectorAll('nav')].find((candidate) => candidate.getAttribute('aria-label') === name)
    const match = /([\d,]+)[–-]/.exec(navigation?.textContent ?? '')
    return match !== null && Number(match[1].replaceAll(',', '')) !== first
  }, { name: label, first: before?.first })
  await frames(page)
  return { moved: true, before, after: axisRange(await navigation.innerText()) }
}

async function hierarchyWindow(page) {
  const region = page.getByRole('region', { name: MATRIX_LABEL })
  const identities = async (selector) => region.locator(selector).evaluateAll((headers) => headers
    .map((header) => header.querySelector('[title]')?.getAttribute('title'))
    .filter((title) => title !== null))
  const rows = await identities('th[scope="row"]')
  const columns = await identities('th[scope="col"]')
  const rowParents = await identities('th[scope="rowgroup"]')
  const columnParents = await identities('th[scope="colgroup"]')
  return {
    rows,
    columns,
    rowParents,
    columnParents,
    rowOverlap: rowParents.filter((parent) => rows.includes(parent)),
    columnOverlap: columnParents.filter((parent) => columns.includes(parent)),
  }
}

async function toggleAndMeasure(page, control, checked) {
  const before = await matrixFacts(page)
  const from = performance.now()
  await control.setChecked(checked)
  await frames(page)
  return { ms: performance.now() - from, before, after: await matrixFacts(page) }
}

async function largestVisibleCell(page) {
  const buttons = page.getByRole('region', { name: MATRIX_LABEL }).locator('tbody button[aria-label]')
  const candidates = await buttons.evaluateAll((elements) => elements.map((element, index) => {
    const label = element.getAttribute('aria-label') ?? ''
    const match = /:\s*([\d,]+) dependenc(?:y|ies)$/.exec(label)
    return { index, label, count: match ? Number(match[1].replaceAll(',', '')) : -1 }
  }))
  return candidates.reduce((largest, candidate) => candidate.count > largest.count ? candidate : largest, { index: -1, label: '', count: -1 })
}

async function largestDependencyGroup(drawer) {
  const summaries = drawer.locator('summary[aria-label]')
  const candidates = await summaries.evaluateAll((elements) => elements.map((element, index) => {
    const label = element.getAttribute('aria-label') ?? ''
    const match = /,\s*([\d,]+) dependenc(?:y|ies)$/.exec(label)
    return { index, label, count: match ? Number(match[1].replaceAll(',', '')) : -1 }
  }))
  return candidates.reduce((largest, candidate) => candidate.count > largest.count ? candidate : largest, { index: -1, label: '', count: -1 })
}

export const ENTITY_MATRIX_SCENARIO = {
  id: 'F12',
  title: 'Entity matrix (dense ontology interactions)',
  core: false,
  url: () => '/entity-matrix',
  async ready({ page }) {
    await visible(page.getByRole('heading', { name: 'Entity matrix', exact: true }))
    await selectBlueprint(page, 'service')
    const facts = await matrixFacts(page)
    return { marker: 'service matrix', details: facts }
  },
  actions: [
    {
      name: 'page source rows independently',
      async run({ page, now }) {
        const from = now()
        const details = await pageAxis(page, 'Source rows')
        return details.skipped ? details : { ms: now() - from, details }
      },
    },
    {
      name: 'page target columns independently',
      async run({ page, now }) {
        const from = now()
        const details = await pageAxis(page, 'Target columns')
        return details.skipped ? details : { ms: now() - from, details }
      },
    },
    {
      name: 'disable and restore one relation type',
      async run({ page, now }) {
        const from = now()
        await page.getByRole('button', { name: 'Relation types', exact: true }).click()
        const checkbox = page.getByRole('checkbox', { name: /\(.+ \/ .+\)$/ }).first()
        if (!(await checkbox.waitFor({ timeout: 5000 }).then(() => true).catch(() => false))) {
          await page.keyboard.press('Escape')
          return { skipped: 'no enabled relation type' }
        }
        const relation = await checkbox.evaluate((input) => (
          [...input.labels ?? []].map((label) => label.innerText.trim()).filter(Boolean).join(' · ')
        ))
        const disabled = await toggleAndMeasure(page, checkbox, false)
        const restored = await toggleAndMeasure(page, checkbox, true)
        await page.keyboard.press('Escape')
        return { ms: now() - from, details: { relation, disabled, restored } }
      },
    },
    {
      name: 'disable and restore descendant relations',
      async run({ page, now }) {
        const control = page.getByRole('switch', { name: 'Include descendant relations' })
        const from = now()
        const disabled = await toggleAndMeasure(page, control, false)
        const restored = await toggleAndMeasure(page, control, true)
        return { ms: now() - from, details: { disabled, restored } }
      },
    },
    {
      name: 'hide empty rows and columns',
      async run({ page, env, now }) {
        const control = page.getByRole('checkbox', { name: 'Hide empty rows and columns', exact: true })
        if ((await control.count()) === 0) return { skipped: 'hide-empty control unavailable' }
        const from = now()
        const descendants = page.getByRole('switch', { name: 'Include descendant relations' })
        await descendants.setChecked(false)
        await page.getByRole('button', { name: 'Relation types', exact: true }).click()
        const relations = page.getByRole('checkbox', { name: /\(.+ \/ .+\)$/ })
        await relations.first().waitFor()
        const relationCount = await relations.count()
        let kept
        for (let index = 0; index < relationCount; index += 1) {
          const relation = relations.nth(index)
          const label = await relation.evaluate((input) => (
            [...input.labels ?? []].map((item) => item.innerText.trim()).filter(Boolean).join(' · ')
          ))
          if (/Service · Depends on \(service \/ depends_on\)$/.test(label)) {
            kept = label
            await relation.setChecked(true)
          } else {
            await relation.setChecked(false)
          }
        }
        await page.keyboard.press('Escape')
        await frames(page)
        if (!kept) return { skipped: 'service depends_on relation unavailable' }
        const hidden = await toggleAndMeasure(page, control, true)
        const droppedRows = hidden.after.rows.total < hidden.before.rows.total
        const droppedColumns = hidden.after.columns.total < hidden.before.columns.total
        if (env.rung >= 10_000 && (!droppedRows || !droppedColumns)) {
          throw new Error(`hide-empty did not reduce both axes (${hidden.before.rows.total}/${hidden.before.columns.total} to ${hidden.after.rows.total}/${hidden.after.columns.total})`)
        }
        return { ms: now() - from, details: { relation: kept, droppedRows, droppedColumns, ...hidden } }
      },
    },
    {
      name: 'switch workload hierarchy from composition to deployment',
      async run({ page, now }) {
        const from = now()
        await selectBlueprint(page, 'workload')
        const before = await matrixFacts(page)
        const beforeHierarchy = await hierarchyWindow(page)
        const switchStart = now()
        await selectOption(page, 'Hierarchy', 'deployment')
        const switched = now()
        const after = await matrixFacts(page)
        const afterHierarchy = await hierarchyWindow(page)
        const regrouped = JSON.stringify(beforeHierarchy) !== JSON.stringify(afterHierarchy)
        if (!regrouped) throw new Error('workload hierarchy switch did not change visible parent headers or order')
        return {
          ms: switched - from,
          details: { hierarchyMs: switched - switchStart, regrouped, before, after, beforeHierarchy, afterHierarchy },
        }
      },
    },
    {
      name: 'measure overlapping domain scopes',
      async run({ page, env, now }) {
        const from = now()
        await selectOption(page, 'Hierarchy', 'composition')
        await selectBlueprint(page, 'domain')
        const rows = await pageAxisToLast(page, 'Source rows')
        const columns = await pageAxisToLast(page, 'Target columns')
        const window = await hierarchyWindow(page)
        const overlaps = window.rowOverlap.length > 0 && window.columnOverlap.length > 0
        if (env.rung >= 10_000 && !overlaps) throw new Error('dense domain window did not contain an ancestor and descendant on both axes')
        return { ms: now() - from, details: { overlaps, rows, columns, window } }
      },
    },
    {
      name: 'open and page a large dependency group',
      async run({ page, now }) {
        const from = now()
        const cell = await largestVisibleCell(page)
        if (cell.count <= 20) return { skipped: `largest visible domain cell has ${cell.count} dependencies` }
        const drawerStart = now()
        await page.getByRole('region', { name: MATRIX_LABEL }).locator('tbody button[aria-label]').nth(cell.index).click()
        const drawer = page.getByRole('dialog')
        await visible(drawer)
        await visible(drawer.locator('summary[aria-label]').first())
        const drawerMs = now() - drawerStart
        const group = await largestDependencyGroup(drawer)
        if (group.count <= 20) return { skipped: `largest dependency group has ${group.count} dependencies` }
        const groupStart = now()
        const summary = drawer.locator('summary[aria-label]').nth(group.index)
        if ((await summary.getAttribute('aria-expanded')) !== 'true') await summary.click()
        const pagination = drawer.getByRole('navigation', { name: /^Dependencies in / })
        await visible(pagination)
        await frames(page)
        const groupMs = now() - groupStart
        const pageStart = now()
        const next = pagination.getByRole('button', { name: 'Next page' })
        const beforePage = await pagination.locator('[aria-current="page"]').textContent()
        const beforeCards = await drawer.locator('article').allTextContents()
        await next.click()
        await page.waitForFunction(({ label, pageText, cards }) => {
          const dialog = document.querySelector('[role="dialog"]')
          const navigation = [...dialog?.querySelectorAll('nav') ?? []].find((nav) => nav.getAttribute('aria-label')?.startsWith(label))
          const current = navigation?.querySelector('[aria-current="page"]')?.textContent
          const shown = [...dialog?.querySelectorAll('article') ?? []].map((article) => article.textContent)
          return current !== pageText || JSON.stringify(shown) !== JSON.stringify(cards)
        }, { label: 'Dependencies in ', pageText: beforePage, cards: beforeCards })
        await frames(page)
        const afterPage = await pagination.locator('[aria-current="page"]').textContent()
        const afterCards = await drawer.locator('article').allTextContents()
        return {
          ms: now() - from,
          details: {
            cell: cell.label,
            cellDependencies: cell.count,
            group: group.label,
            groupDependencies: group.count,
            dependencyPages: Math.ceil(group.count / 20),
            drawerMs,
            groupMs,
            pageMs: now() - pageStart,
            beforePage,
            afterPage,
            cardsChanged: JSON.stringify(beforeCards) !== JSON.stringify(afterCards),
          },
        }
      },
    },
  ],
}
