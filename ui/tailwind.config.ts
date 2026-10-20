import type { Config } from 'tailwindcss'

export default {
  content: ['./src/**/*.{vue,ts}'],
  prefix: 'qsl-',
  corePlugins: { preflight: false },
} satisfies Config
