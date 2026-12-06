import type { MigrationLinkChoice, MigrationReceivedLink } from './migration-api'

/** Applies the operator's shortcut only to checked, undecided rows; it never resolves ties. */
export function chooseFirstMigrationCards(
  rows: readonly MigrationReceivedLink[],
  choices: Readonly<Record<string, MigrationLinkChoice>>,
  checkedIds: ReadonlySet<string>,
  designOrder: Readonly<Record<string, number | null | undefined>>,
): Record<string, MigrationLinkChoice> {
  const result = { ...choices }
  for (const row of rows) {
    if (
      !checkedIds.has(row.sourceReceivedId) ||
      result[row.sourceReceivedId] !== undefined ||
      row.initialChoice != null ||
      row.issues.length ||
      !row.candidates.length
    )
      continue
    const orders = row.candidates.map((card) => designOrder[card.sourceDesignId])
    const knownOrders = orders.filter(
      (order): order is number => typeof order === 'number' && Number.isInteger(order),
    )
    if (knownOrders.length !== orders.length) continue
    const firstOrder = Math.min(...knownOrders)
    const first = row.candidates.filter((card) => designOrder[card.sourceDesignId] === firstOrder)
    if (first.length === 1) result[row.sourceReceivedId] = { cardId: first[0].previewKey }
  }
  return result
}

export function unresolvedMigrationLinks(
  rows: readonly MigrationReceivedLink[],
  choices: Readonly<Record<string, MigrationLinkChoice>>,
): MigrationReceivedLink[] {
  return rows.filter(
    (row) =>
      row.candidates.length > 0 &&
      row.initialChoice == null &&
      choices[row.sourceReceivedId] === undefined,
  )
}

/** Read both published saved choices and new multiple selections at the migration boundary. */
export function selectedMigrationCards(choice: MigrationLinkChoice | null | undefined): string[] {
  return choice?.cardIds ?? (choice?.cardId ? [choice.cardId] : [])
}
