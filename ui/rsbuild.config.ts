import { rsbuildConfig } from '@halo-dev/ui-plugin-bundler-kit'

export default rsbuildConfig({ rsbuild: { source: { assetsInclude: [/\.(md|txt)$/] } } })
