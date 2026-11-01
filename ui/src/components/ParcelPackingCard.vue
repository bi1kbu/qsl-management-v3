<script setup lang="ts">
import type { Card } from '../card-api'
import { cardTypeText } from '../card-presentation'
defineProps<{ card: Card }>()
</script>
<template>
  <div class="qsl-min-w-0 qsl-space-y-1 qsl-text-sm">
    <p>{{ cardTypeText(card.type) }} · {{ card.designName }}</p>
    <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">
      {{ card.cardId }} · 版本 {{ card.version }}
    </p>
    <p v-if="card.eyeball">
      卡面完整呼号：{{ card.eyeball.fields.stationCallsign || '未知' }} ↔
      {{ card.eyeball.fields.call || '未知' }}
    </p>
    <p v-for="qso in card.qsoSnapshots" :key="qso.qsoId" class="qsl-break-all">
      卡面完整呼号：{{ qso.stationCallsign || '未知' }} ↔ {{ qso.call || '未知' }} · QSO
      {{ qso.qsoId }}
    </p>
  </div>
</template>
