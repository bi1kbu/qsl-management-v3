<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { IconBookRead, VButton, VCard, VPageHeader } from '@halo-dev/components'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { readManual } from '../manual-content'
import source from '../../../docs/operations/workflow-manual.md?raw'

const chapters = readManual(source)
const route = useRoute()
const router = useRouter()
const heading = ref<HTMLElement>()
const readingPositions = new Map<number, number>()
const index = computed(() => {
  const found = chapters.findIndex((chapter) => `#${chapter.id}` === route.hash)
  return found < 0 ? 0 : found
})
const current = computed(() => chapters[index.value])
const target = (id: string) => ({ path: route.path, query: route.query, hash: `#${id}` })

function followChapter(event: MouseEvent) {
  if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
  if (!(event.target instanceof Element)) return
  const link = event.target.closest('a')
  const href = link?.getAttribute('href')
  if (!href?.startsWith('#')) return
  const id = decodeURIComponent(href.slice(1))
  if (!chapters.some((chapter) => chapter.id === id)) return
  event.preventDefault()
  void router.push(target(id))
}

watch(index, async (next, previous) => {
  readingPositions.set(previous, window.scrollY)
  await nextTick()
  window.scrollTo({ top: readingPositions.get(next) ?? 0, left: 0 })
  heading.value?.focus({ preventScroll: true })
})
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="使用手册">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext /></template>
    </VPageHeader>
    <div class="qsl-grid qsl-items-start qsl-gap-4 qsl-p-4 lg:qsl-grid-cols-[16rem_minmax(0,1fr)]">
      <VCard
        title="目录"
        class="lg:qsl-sticky lg:qsl-top-4 lg:qsl-max-h-[calc(100vh-2rem)] lg:qsl-overflow-y-auto"
      >
        <nav aria-label="手册章节" class="qsl-flex qsl-flex-col qsl-gap-1">
          <RouterLink
            v-for="chapter in chapters"
            :key="chapter.id"
            :to="target(chapter.id)"
            :aria-current="current.id === chapter.id ? 'page' : undefined"
            class="qsl-rounded qsl-px-3 qsl-py-2 qsl-text-sm qsl-text-gray-700 hover:qsl-bg-gray-100 focus-visible:qsl-outline focus-visible:qsl-outline-2 focus-visible:qsl-outline-gray-500"
            :class="{ 'qsl-bg-gray-100 qsl-font-medium': current.id === chapter.id }"
          >
            {{ chapter.title }}
          </RouterLink>
        </nav>
      </VCard>
      <VCard class="qsl-min-w-0">
        <template #header>
          <h2
            :id="current.id"
            ref="heading"
            tabindex="-1"
            class="card-header-title qsl-scroll-mt-4 focus:qsl-outline-none"
          >
            {{ current.title }}
          </h2>
        </template>
        <article
          class="qsl-manual"
          :aria-label="current.title"
          @click="followChapter"
          v-html="current.html"
        />
        <template #footer>
          <div
            class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2 qsl-p-4"
          >
            <VButton
              :disabled="index === 0"
              :route="index > 0 ? target(chapters[index - 1].id) : undefined"
            >
              上一章
            </VButton>
            <span class="qsl-text-xs qsl-text-gray-500"
              >{{ index + 1 }} / {{ chapters.length }}</span
            >
            <VButton
              :disabled="index === chapters.length - 1"
              :route="index < chapters.length - 1 ? target(chapters[index + 1].id) : undefined"
            >
              下一章
            </VButton>
          </div>
        </template>
      </VCard>
    </div>
  </section>
</template>

<style scoped>
.qsl-manual {
  @apply qsl-text-sm qsl-leading-7 qsl-text-gray-700;
  overflow-wrap: anywhere;
}
.qsl-manual :deep(p),
.qsl-manual :deep(ul),
.qsl-manual :deep(ol),
.qsl-manual :deep(table),
.qsl-manual :deep(pre) {
  @apply qsl-mb-4;
}
.qsl-manual :deep(h3) {
  @apply qsl-mb-3 qsl-mt-6 qsl-text-base qsl-font-semibold qsl-text-gray-900;
}
.qsl-manual :deep(ul) {
  @apply qsl-list-disc qsl-pl-6;
}
.qsl-manual :deep(ol) {
  @apply qsl-list-decimal qsl-pl-6;
}
.qsl-manual :deep(li + li) {
  @apply qsl-mt-2;
}
.qsl-manual :deep(a) {
  @apply qsl-text-blue-600 qsl-underline qsl-underline-offset-2;
}
.qsl-manual :deep(strong) {
  @apply qsl-font-semibold qsl-text-gray-900;
}
.qsl-manual :deep(table) {
  @apply qsl-block qsl-w-full qsl-overflow-x-auto qsl-border-collapse qsl-text-left qsl-leading-6;
}
.qsl-manual :deep(th),
.qsl-manual :deep(td) {
  @apply qsl-border qsl-border-gray-200 qsl-px-3 qsl-py-2 qsl-align-top;
}
.qsl-manual :deep(th) {
  @apply qsl-bg-gray-50 qsl-font-medium qsl-text-gray-900;
}
.qsl-manual :deep(pre) {
  @apply qsl-overflow-x-auto qsl-rounded qsl-bg-gray-50 qsl-p-3 qsl-text-xs;
  white-space: pre-wrap;
}
.qsl-manual :deep(code) {
  @apply qsl-rounded qsl-bg-gray-50 qsl-px-1 qsl-text-xs;
}
.qsl-manual :deep(> :first-child) {
  margin-top: 0;
}
.qsl-manual :deep(> :last-child) {
  margin-bottom: 0;
}
</style>
