<script setup lang="ts">
import { VButton, VCard, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, requestFailure } from '../api'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const { data, loading, failure, run } =
  useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const callsign = ref('')
const saving = ref(false)
const saveError = ref('')
const createdId = ref('')
const submission = createSubmission()
const dirty = computed(() => callsign.value.trim().length > 0)
useUnsavedForm(dirty, saving)
const load = () => run(api.instances)
onMounted(load)

async function createInstance() {
  if (saving.value || !callsign.value.trim()) return
  saving.value = true
  saveError.value = ''
  try {
    const input = { callsign: callsign.value.trim() }
    const created = await api.createInstance({ ...input, requestId: submission.forBody(input) })
    callsign.value = ''
    submission.reset()
    createdId.value = created.callsignId
    await load()
  } catch (error) {
    saveError.value = requestFailure(error).message
  } finally {
    saving.value = false
  }
}

function createdAt(value: string) {
  return new Date(value).toLocaleString('zh-CN', { hour12: false })
}
</script>

<template>
  <section class="qsl-page">
    <VPageHeader title="团队管理" />
    <div class="qsl-content">
      <p class="qsl-muted">范围：团队（站点） · 只显示当前账号有权访问的呼号实例</p>
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <VCard v-if="data.canCreate" title="创建我方呼号">
          <form class="qsl-create-instance" @submit.prevent="createInstance">
            <label class="qsl-field">
              <span>呼号 <span aria-label="必填">*</span></span>
              <input
                v-model="callsign"
                required
                maxlength="64"
                placeholder="例如 BI1KBU/P"
                :disabled="saving"
              />
              <span class="qsl-help">相同呼号可以创建独立实例；创建时同时建立唯一默认活动。</span>
            </label>
            <VButton
              type="secondary"
              :loading="saving"
              :disabled="saving || !dirty"
              @click="createInstance"
              >创建实例</VButton
            >
          </form>
          <p v-if="saveError" class="qsl-error" role="alert">{{ saveError }}</p>
          <p v-if="createdId" class="qsl-success" role="status">
            实例与默认活动已保存。请在下方选择进入。
          </p>
        </VCard>
        <VCard title="可访问实例">
          <div v-if="data.items.length === 0" class="qsl-state">
            <h2>尚无可访问的呼号实例</h2>
            <p>{{ data.canCreate ? '创建我方呼号后即可开始录入通联。' : '请联系呼号管理员。' }}</p>
          </div>
          <div v-else class="qsl-table-scroll">
            <table class="qsl-table">
              <thead>
                <tr>
                  <th>呼号 / 实例标识</th>
                  <th>创建时间</th>
                  <th>管理者</th>
                  <th>默认活动</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="instance in data.items" :key="instance.callsignId">
                  <td>
                    <strong>{{ instance.callsign }}</strong>
                    <div class="qsl-id">{{ instance.callsignId }}</div>
                  </td>
                  <td>{{ createdAt(instance.createdAt) }}</td>
                  <td>{{ instance.ownerUsername }}</td>
                  <td>{{ instance.defaultActivity.name }}</td>
                  <td>
                    <RouterLink
                      :to="{
                        name: 'QslContactsOverview',
                        query: { callsignId: instance.callsignId },
                      }"
                      class="qsl-link"
                      >进入通联业务</RouterLink
                    >
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </VCard>
      </template>
    </div>
  </section>
</template>
