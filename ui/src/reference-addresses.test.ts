import { readFileSync } from 'node:fs'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { ModuleKind, transpileModule } from 'typescript'
import { afterEach, expect, it, vi } from 'vitest'
import type { ProfileAddress, SharedProfile } from './reference-api'
import { verifiedAtUtc } from './reference-form'
import { postalAddressText } from './postal-address'

const filename = 'ReferenceAddresses.vue'
const source = readFileSync(new URL(`./components/${filename}`, import.meta.url), 'utf8')
const script = compileScript(parse(source, { filename }).descriptor, { id: filename })
const compiled = transpileModule(script.content, {
  compilerOptions: { module: ModuleKind.CommonJS },
}).outputText
const scopes: vue.EffectScope[] = []
afterEach(() => scopes.splice(0).forEach((scope) => scope.stop()))

it.each([null, ''])(
  'keeps a historical missing recipient editable and requires completion: %s',
  async (recipient) => {
    const address: ProfileAddress = {
      id: 'address-one',
      recipient,
      addressLine1: '行政区',
      addressLine2: '原始地址',
      country: null,
      postalCode: null,
      phone: null,
      email: 'original@example.invalid',
      instructions: '原备注',
      source: null,
      verifiedAt: null,
      deleted: false,
      createdBy: null,
      createdAt: null,
      updatedBy: null,
      updatedAt: null,
    }
    const profile: SharedProfile = {
      id: 'profile-one',
      subject: 'BA1ABC',
      note: null,
      email: null,
      deleted: false,
      version: 3,
      auditPending: false,
      claimed: false,
      canDelete: true,
      canRetryAudit: false,
      candidates: [],
      addresses: [address],
      defaultAddressId: null,
      createdBy: null,
      createdAt: null,
      updatedBy: null,
      updatedAt: null,
    }
    const original = JSON.stringify(profile)
    const saveAddress = vi.fn().mockResolvedValue(profile)
    const modules: Record<string, unknown> = {
      vue,
      '@halo-dev/components': { Dialog: {} },
      '../reference-api': { referenceApi: { saveAddress } },
      '../reference-form': { verifiedAtUtc },
      '../postal-address': { postalAddressText },
      '../time-display': {},
      '../use-time-display': { useTimeDisplay: () => ({ timeZone: vue.ref('UTC') }) },
      '../use-unsaved-form': { useUnsavedForm: () => {} },
      './ListFilterToggle.vue': {},
      './UtcDateTimePicker.vue': {},
      './PostalAddressFields.vue': {},
    }
    type Setup = {
      edit(value: ProfileAddress): void
      save(): Promise<void>
      form: vue.Ref<{ recipient: string; addressLine1: string; addressLine2: string }>
    }
    const exports = {} as { default: { setup: (props: unknown, context: unknown) => Setup } }
    new Function('require', 'exports', compiled)((name: string) => {
      if (!(name in modules)) throw new Error(`Unexpected address dependency: ${name}`)
      return modules[name]
    }, exports)
    const scope = vue.effectScope()
    scopes.push(scope)
    const page = scope.run(() =>
      exports.default.setup(
        {
          profile,
          busy: false,
          perform: async (action: () => Promise<SharedProfile>) => {
            await action()
            return true
          },
        },
        { expose: () => {} },
      ),
    )!
    page.edit(address)
    expect(page.form.value.recipient).toBe('')
    await page.save()
    expect(saveAddress).not.toHaveBeenCalled()
    page.form.value.recipient = '已核对收件人'
    page.form.value.addressLine2 = ' '
    await page.save()
    expect(saveAddress).not.toHaveBeenCalled()
    page.form.value.addressLine2 = '原始地址'
    await page.save()
    expect(saveAddress).toHaveBeenCalledWith(
      'profile-one',
      'address-one',
      expect.objectContaining({
        recipient: '已核对收件人',
        addressLine1: '行政区',
        addressLine2: '原始地址',
        email: 'original@example.invalid',
        instructions: '原备注',
        version: 3,
      }),
    )
    expect(JSON.stringify(profile)).toBe(original)
  },
)
