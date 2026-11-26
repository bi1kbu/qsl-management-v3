import { axiosInstance } from '@halo-dev/api-client'

export interface QsoBandOption {
  name: string
  from: string
  to: string
}

export interface QsoFieldOptions {
  version: string
  modes: Record<string, string[]>
  bands: QsoBandOption[]
  propModes: string[]
  continents: string[]
  arrlSections: string[]
}

export async function getQsoFieldOptions(): Promise<QsoFieldOptions> {
  const response = await axiosInstance.get<QsoFieldOptions>(
    '/apis/console.api.qsl.halo.run/v1alpha1/qso-field-options',
  )
  return response.data
}

function decimalParts(value: string): { whole: string; fraction: string } | undefined {
  const normalized = value.trim()
  const match = /^(\d+)(?:\.(\d+))?$/.exec(normalized)
  if (!match) return undefined
  const whole = match[1].replace(/^0+(?=\d)/, '')
  const fraction = (match[2] ?? '').replace(/0+$/, '')
  return { whole, fraction }
}

/** Exact decimal comparison for MHz strings; rejects exponent and non-decimal input. */
export function compareDecimal(left: string, right: string): number | undefined {
  const a = decimalParts(left)
  const b = decimalParts(right)
  if (!a || !b) return undefined
  if (a.whole.length !== b.whole.length) return a.whole.length < b.whole.length ? -1 : 1
  if (a.whole !== b.whole) return a.whole < b.whole ? -1 : 1
  const places = Math.max(a.fraction.length, b.fraction.length)
  const af = a.fraction.padEnd(places, '0')
  const bf = b.fraction.padEnd(places, '0')
  return af === bf ? 0 : af < bf ? -1 : 1
}

export function bandsForFrequency(frequency: string, bands: QsoBandOption[]): string[] {
  if (!decimalParts(frequency)) return []
  return bands
    .filter((band) => {
      const aboveLower = compareDecimal(frequency, band.from)
      const belowUpper = compareDecimal(frequency, band.to)
      return (
        aboveLower !== undefined && belowUpper !== undefined && aboveLower >= 0 && belowUpper <= 0
      )
    })
    .map((band) => band.name)
}

export function frequencyMatchesBand(
  frequency: string,
  bandName: string,
  bands: QsoBandOption[],
): boolean {
  return bandsForFrequency(frequency, bands).includes(bandName.trim().toLowerCase())
}

/** Undefined preserves a manually supplied band. An empty string clears an obsolete suggestion. */
export function nextDerivedBand(
  matches: readonly string[],
  current: string,
  previousSuggestion: string | undefined,
): string | undefined {
  if (current.trim() && current !== previousSuggestion) return undefined
  return matches.length === 1 ? matches[0] : ''
}
