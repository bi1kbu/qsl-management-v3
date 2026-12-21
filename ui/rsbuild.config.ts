import { rsbuildConfig } from '@halo-dev/ui-plugin-bundler-kit'

export default rsbuildConfig({
  rsbuild: {
    source: { assetsInclude: [/\.(md|txt)$/] },
    // Halo exports ProseMirror's Decoration at runtime. Its barrel types also export
    // Tiptap's unrelated Decoration, so resolve the view types from their own module.
    output: { externals: { '@tiptap/pm/view': 'RichTextEditor' } },
  },
})
