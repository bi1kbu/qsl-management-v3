<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import type { QsoInput } from '../api'

const form = defineModel<QsoInput>({ required: true })
defineProps<{ disabled: boolean }>()
</script>

<template>
  <VCard title="通联事实">
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.stationCallsign"
        type="text"
        label="本次我方完整呼号 *"
        required
        maxlength="64"
        :delay="0"
        help="填写本次实际使用的完整呼号，保留 /P、/MM 等实际后缀。"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.call"
        type="text"
        label="对方完整呼号 *"
        required
        maxlength="64"
        :delay="0"
        placeholder="例如 BA1ABC/P"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.qsoDate"
        type="date"
        label="通联日期（UTC）*"
        required
        :delay="0"
        help="录入始终使用 UTC；页面时间显示开关只影响已保存时间的展示。"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.timeOn"
        type="text"
        label="开始时间（UTC）*"
        required
        maxlength="8"
        inputmode="text"
        :delay="0"
        placeholder="HH:mm 或 HH:mm:ss"
        help="只知道分钟时不要补写秒数。"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.mode"
        type="text"
        label="模式 *"
        required
        maxlength="32"
        :delay="0"
        placeholder="例如 SSB、CW、FT8"
      />
      <p class="qsl-self-center qsl-pb-4 qsl-text-xs qsl-text-gray-500">
        频率与波段至少填写一项；只知道波段时可留空频率。
      </p>
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.band"
        type="text"
        label="波段"
        maxlength="32"
        :delay="0"
        placeholder="例如 20m"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.freq"
        type="text"
        label="频率（MHz）"
        inputmode="decimal"
        :delay="0"
        placeholder="例如 14.250"
      />
    </fieldset>
  </VCard>
  <VCard title="双方位置资料">
    <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      双方各至少填写一项已知资料。邮寄地址独立保存，不代表对方架台位置。
    </p>
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.myCity"
        type="text"
        label="我方通联地点（城市）"
        maxlength="500"
        :delay="0"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.myGridsquare"
        type="text"
        label="我方网格"
        maxlength="8"
        :delay="0"
        placeholder="例如 OM89"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.qth"
        type="text"
        label="对方通联地点"
        maxlength="500"
        :delay="0"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.gridsquare"
        type="text"
        label="对方网格"
        maxlength="8"
        :delay="0"
      />
      <div class="sm:qsl-col-span-2">
        <FormKit
          outer-class="!qsl-py-0"
          v-model="form.address"
          type="text"
          label="对方邮寄地址"
          maxlength="2000"
          :delay="0"
        />
      </div>
    </fieldset>
  </VCard>
</template>
