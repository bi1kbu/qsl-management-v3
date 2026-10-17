<script setup lang="ts">
import type { Qso } from '../api'

defineProps<{ items: Qso[] }>()
</script>

<template>
  <div class="qsl-table-scroll">
    <table class="qsl-table">
      <thead>
        <tr>
          <th>开始时间（UTC）</th>
          <th>我方呼号</th>
          <th>对方呼号</th>
          <th>模式</th>
          <th>波段 / 频率</th>
          <th>位置资料</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="qso in items" :key="qso.qsoId">
          <td class="qsl-nowrap">{{ qso.qsoDate }} {{ qso.timeOn }}</td>
          <td>{{ qso.stationCallsign }}</td>
          <td>
            <strong>{{ qso.call }}</strong>
          </td>
          <td>{{ qso.mode }}</td>
          <td>
            <div>{{ qso.band || '波段未知' }}</div>
            <span class="qsl-muted">{{ qso.freq ? `${qso.freq} MHz` : '频率未知' }}</span>
          </td>
          <td>
            <details>
              <summary>查看双方位置</summary>
              <dl class="qsl-record-location">
                <dt>我方通联地点（城市）</dt>
                <dd>{{ qso.myCity || '未知' }}</dd>
                <dt>我方网格</dt>
                <dd>{{ qso.myGridsquare || '未知' }}</dd>
                <dt>对方通联地点</dt>
                <dd>{{ qso.qth || '未知' }}</dd>
                <dt>对方邮寄地址</dt>
                <dd>{{ qso.address || '未知' }}</dd>
                <dt>对方网格</dt>
                <dd>{{ qso.gridsquare || '未知' }}</dd>
              </dl>
            </details>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
