interface Suggestion {
  value: string
  label: string
}

export function countrySuggestions(query: string, english?: boolean): Promise<Suggestion[]>
export function regionSuggestions(country: string, query: string, english?: boolean): Promise<Suggestion[]>
export function bindPostalSuggestions(
  countryInput: HTMLInputElement,
  regionInput: HTMLInputElement,
  english?: boolean,
): () => void
