import { readFileSync } from 'node:fs'
import { ModuleKind, ScriptTarget, transpileModule } from 'typescript'
import { expect, it, vi } from 'vitest'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { requestFailure } from './request-failure'

it('批量基本建档逐条处理，QRZ 会话过期时保留失败及未处理的选择', async () => {
  const filename = 'ProfileContactFollowUpList.vue'
  const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
  const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
  const compiled = transpileModule(script.content, {
    compilerOptions: { module: ModuleKind.CommonJS, target: ScriptTarget.ES2022 },
  }).outputText
  const running = vue.ref(false)
  const saveBasicProfileContact = vi
    .fn()
    .mockResolvedValueOnce({ status: 'CREATED', profileId: 'profile-1', email: 'ham@example.test' })
    .mockResolvedValueOnce({ status: 'WEB_SESSION_EXPIRED', profileId: null, email: null })
  const emit = vi.fn()
  const confirm = vi.fn()
  const dependencies: Record<string, unknown> = {
    vue: { ...vue, useModel: () => running },
    '@halo-dev/components': { Dialog: { warning: confirm } },
    '../reference-api': { referenceApi: { saveBasicProfileContact } },
    '../request-failure': { requestFailure },
  }
  const exports = {} as {
    default: {
      setup: (
        props: object,
        context: object,
      ) => {
        selectSubjects: (subjects: string[], checked: boolean) => void
        basicDisabled: vue.ComputedRef<boolean>
        confirmBasic: () => void
        qrzWarning: vue.Ref<boolean>
        runBasic: (subjects: string[]) => Promise<void>
        selected: vue.Ref<string[]>
        saved: vue.ComputedRef<number>
      }
    }
  }
  new Function('require', 'exports', compiled)((name: string) => {
    if (name.endsWith('.vue')) return { default: {} }
    if (!(name in dependencies)) throw new Error(`Unexpected dependency ${name}`)
    return dependencies[name]
  }, exports)
  const scope = vue.effectScope()
  const props = vue.reactive({
    qrzReady: false,
    editorBusy: false,
    draftDirty: false,
    scope: 'all',
  })
  const page = scope.run(() => exports.default.setup(props, { emit, expose() {} }))!
  try {
    page.selectSubjects(['BI1ABC', 'BI1DEF'], true)
    page.selectSubjects(['BI1GHI'], true)
    page.selectSubjects(['BI1ABC'], false)
    page.selectSubjects(['BI1ABC'], true)
    expect(page.selected.value).toEqual(['BI1DEF', 'BI1GHI', 'BI1ABC'])
    expect(page.basicDisabled.value).toBe(false)
    page.confirmBasic()
    expect(page.qrzWarning.value).toBe(true)
    expect(confirm).not.toHaveBeenCalled()
    expect(saveBasicProfileContact).not.toHaveBeenCalled()

    props.qrzReady = true
    page.confirmBasic()
    expect(confirm).toHaveBeenCalledOnce()
    const pending = page.runBasic(['BI1ABC', 'BI1DEF', 'BI1GHI'])
    expect(running.value).toBe(true)
    await pending
    expect(saveBasicProfileContact.mock.calls).toEqual([['BI1ABC'], ['BI1DEF']])
    expect(page.saved.value).toBe(1)
    expect(page.selected.value).toEqual(['BI1DEF', 'BI1GHI'])
    expect(emit.mock.calls).toEqual([['session-expired'], ['completed']])
    expect(running.value).toBe(false)

    props.scope = 'missing-profile'
    await vue.nextTick()
    expect(page.selected.value).toEqual([])
  } finally {
    scope.stop()
  }
})
