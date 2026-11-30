<script setup lang="ts">
import { Dialog, VButton, VCard, VEmpty } from '@halo-dev/components'
import ListFilterToggle from './ListFilterToggle.vue'
import { computed, ref } from 'vue'
import {
  candidateLabels,
  referenceApi,
  type CandidateField,
  type ProfileCandidate,
  type SharedProfile,
} from '../reference-api'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{
  profile: SharedProfile
  busy: boolean
  perform: (action: () => Promise<SharedProfile>) => Promise<boolean>
}>()
const editing = ref<string>()
const open = ref(false)
const showDeleted = ref(false)
const form = ref({ field: 'RIG' as CandidateField, value: '', source: '' })
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(() => open.value && JSON.stringify(form.value) !== baseline.value)
const busy = computed(() => props.busy)
const disabled = computed(() => props.busy || props.profile.deleted || props.profile.auditPending)
const visible = computed(() =>
  props.profile.candidates.filter((item) => item.deleted === showDeleted.value),
)
useUnsavedForm(dirty, busy)
function edit(item?: ProfileCandidate) {
  if (dirty.value) {
    Dialog.warning({
      title: '放弃候选的未保存修改？',
      description: '切换编辑对象将放弃本次输入。',
      confirmText: '放弃并切换',
      cancelText: '继续填写',
      showCancel: true,
      onConfirm: () => begin(item),
    })
  } else begin(item)
}
function begin(item?: ProfileCandidate) {
  editing.value = item?.id
  form.value = { field: item?.field || 'RIG', value: item?.value || '', source: item?.source || '' }
  baseline.value = JSON.stringify(form.value)
  open.value = true
}
async function save() {
  if (disabled.value || !form.value.value.trim()) return
  if (
    await props.perform(() =>
      referenceApi.saveCandidate(props.profile.id, editing.value, {
        ...form.value,
        source: form.value.source || null,
        version: props.profile.version,
      }),
    )
  ) {
    open.value = false
  }
}
function state(item: ProfileCandidate) {
  Dialog.warning({
    title: item.deleted ? '恢复候选？' : '软删除候选？',
    description: `${candidateLabels[item.field]}：${item.value}。${item.deleted ? '恢复后重新进入正常候选。' : '以后填写时将不再推荐此项。已有通联和卡片保留原内容。'}`,
    confirmText: item.deleted ? '恢复候选' : '软删除',
    confirmType: item.deleted ? 'primary' : 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      props.perform(() =>
        referenceApi.candidateState(
          props.profile.id,
          item.id,
          props.profile.version,
          !item.deleted,
        ),
      ),
  })
}
</script>
<template>
  <VCard title="曾用资料候选">
    <template #actions
      ><VButton size="sm" :disabled="disabled" @click="edit()">新增候选</VButton></template
    >
    <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
      曾用资料仅为候选，QSO更正不自动撤回旧候选，使用前请核对；错误资料可人工软删除。每类资料独立累计，不代表曾共同组成台站配置。人工填写的来源仅保存公共说明。
    </p>
    <div class="qsl-mb-4">
      <ListFilterToggle v-model:active="showDeleted">已软删除候选</ListFilterToggle>
    </div>
    <VEmpty
      v-if="!visible.length"
      title="没有此状态的候选"
      message="可切换删除筛选或新增已核对的公共资料。"
    />
    <ul v-else class="qsl-divide-y qsl-divide-gray-100">
      <li
        v-for="item in visible"
        :key="item.id"
        class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-py-3"
      >
        <div class="qsl-min-w-0">
          <p class="qsl-break-words qsl-text-sm">
            {{ candidateLabels[item.field] }} · {{ item.value }}
          </p>
          <p class="qsl-mt-1 qsl-break-words qsl-text-xs qsl-text-gray-500">
            来源：{{ item.source || '未填写' }} · {{ item.deleted ? '已软删除' : '正常' }}
          </p>
        </div>
        <div class="qsl-flex qsl-gap-2">
          <VButton v-if="!item.deleted" size="sm" :disabled="disabled" @click="edit(item)"
            >编辑</VButton
          ><VButton
            :type="item.deleted ? 'default' : 'danger'"
            size="sm"
            :disabled="disabled || dirty"
            @click="state(item)"
            >{{ item.deleted ? '人工恢复' : '软删除' }}</VButton
          >
        </div>
      </li>
    </ul>
    <form v-if="open" class="qsl-mt-4 qsl-max-w-3xl qsl-space-y-4" @submit.prevent="save">
      <fieldset :disabled="disabled" class="qsl-space-y-4">
        <FormKit
          v-model="form.field"
          type="select"
          label="资料类别"
          :options="candidateLabels"
          :disabled="Boolean(editing)"
          :delay="0"
        />
        <FormKit
          v-model="form.value"
          type="text"
          label="候选值 *"
          required
          :delay="0"
          :help="
            form.field === 'RIG' || form.field === 'ANTENNA'
              ? '填写正式型号的准确名称或别名；未知名称须先在电台设备库维护。'
              : undefined
          "
        /><FormKit v-model="form.source" type="text" label="公共来源说明" :delay="0" />
        <VButton type="secondary" :disabled="!dirty || !form.value.trim()" @click="save"
          >保存候选</VButton
        >
      </fieldset>
    </form>
  </VCard>
</template>
