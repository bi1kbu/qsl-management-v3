<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { computed, nextTick, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, requestFailure, type CallsignInstance } from '../api'
import { emptyQso, qsoFormErrors } from '../qso-form'
import { createSubmission } from '../submission'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const form = ref(emptyQso(props.instance.callsign))
const initialBody = JSON.stringify(form.value)
const dirty = computed(() => JSON.stringify(form.value) !== initialBody)
const saving = ref(false)
const errors = ref<string[]>([])
const errorsElement = ref<HTMLElement>()
const savedId = ref('')
const submission = createSubmission()
useUnsavedForm(dirty, saving)

async function save() {
  if (saving.value || !props.instance.canWrite) return
  errors.value = qsoFormErrors(form.value)
  if (errors.value.length) {
    await nextTick()
    errorsElement.value?.focus()
    return
  }
  saving.value = true
  savedId.value = ''
  const input = { ...form.value }
  try {
    const saved = await api.createQso(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    savedId.value = saved.qsoId
    submission.reset()
    form.value = emptyQso(props.instance.callsign)
  } catch (error) {
    errors.value = [requestFailure(error).message]
    await nextTick()
    errorsElement.value?.focus()
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-stack qsl-form-width">
    <header class="qsl-heading">
      <div>
        <h1>录入日志</h1>
        <p class="qsl-muted">
          活动：{{ instance.defaultActivity.name }} · 保存到 {{ instance.callsign }}
        </p>
      </div>
    </header>
    <VCard v-if="!instance.canWrite" title="当前实例只读"
      ><p>当前账号可以查看通联记录，不能录入日志。</p></VCard
    >
    <form v-else class="qsl-stack" novalidate @submit.prevent="save">
      <div v-if="savedId" class="qsl-notice qsl-success" role="status">
        <p>通联已保存，可继续录入下一条。</p>
        <RouterLink
          :to="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
          class="qsl-link"
          >查看通联记录 →</RouterLink
        >
      </div>
      <div
        v-if="errors.length"
        ref="errorsElement"
        class="qsl-notice qsl-error"
        role="alert"
        tabindex="-1"
      >
        <h2>请核对后重新保存</h2>
        <ul>
          <li v-for="error in errors" :key="error">{{ error }}</li>
        </ul>
      </div>
      <VCard title="通联事实">
        <fieldset :disabled="saving" class="qsl-form-grid">
          <label class="qsl-field"
            ><span>本次我方完整呼号 *</span
            ><input v-model="form.stationCallsign" required maxlength="64" /><span class="qsl-help"
              >默认来自当前实例，可填写本次实际使用的完整后缀。</span
            ></label
          >
          <label class="qsl-field"
            ><span>对方完整呼号 *</span
            ><input v-model="form.call" required maxlength="64" placeholder="例如 BA1ABC/P"
          /></label>
          <label class="qsl-field"
            ><span>通联日期（UTC）*</span><input v-model="form.qsoDate" type="date" required
          /></label>
          <label class="qsl-field"
            ><span>开始时间（UTC）*</span
            ><input
              v-model="form.timeOn"
              required
              placeholder="HH:mm 或 HH:mm:ss"
              inputmode="text"
              maxlength="8"
            /><span class="qsl-help">只知道分钟时不要补写秒数。</span></label
          >
          <label class="qsl-field"
            ><span>模式 *</span
            ><input v-model="form.mode" required maxlength="32" placeholder="例如 SSB、CW、FT8"
          /></label>
          <div class="qsl-field">
            <span>频率与波段</span
            ><span class="qsl-help">至少填写一项；只知道波段时可留空频率。</span>
          </div>
          <label class="qsl-field"
            ><span>波段</span><input v-model="form.band" maxlength="32" placeholder="例如 20m"
          /></label>
          <label class="qsl-field"
            ><span>频率（MHz）</span
            ><input v-model="form.freq" inputmode="decimal" placeholder="例如 14.250"
          /></label>
        </fieldset>
      </VCard>
      <VCard title="双方位置资料">
        <p class="qsl-help qsl-section-help">
          双方各至少填写一项已知资料。邮寄地址独立保存，不代表对方架台位置。
        </p>
        <fieldset :disabled="saving" class="qsl-form-grid">
          <label class="qsl-field"
            ><span>我方通联地点（城市）</span><input v-model="form.myCity" maxlength="500"
          /></label>
          <label class="qsl-field"
            ><span>我方网格</span
            ><input v-model="form.myGridsquare" maxlength="8" placeholder="例如 OM89"
          /></label>
          <label class="qsl-field"
            ><span>对方通联地点</span><input v-model="form.qth" maxlength="500"
          /></label>
          <label class="qsl-field"
            ><span>对方网格</span><input v-model="form.gridsquare" maxlength="8"
          /></label>
          <label class="qsl-field qsl-span"
            ><span>对方邮寄地址</span><input v-model="form.address" maxlength="2000"
          /></label>
        </fieldset>
      </VCard>
      <div class="qsl-actions">
        <VButton type="secondary" :loading="saving" :disabled="saving || !dirty" @click="save"
          >保存通联</VButton
        >
        <span class="qsl-help">{{
          saving ? '正在保存，请等待结果。' : '保存后可继续录入；离开未保存内容前会再次提醒。'
        }}</span>
      </div>
    </form>
  </div>
</template>
