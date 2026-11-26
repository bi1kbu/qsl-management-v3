<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { IconBookRead, VButton, VCard, VPageHeader } from '@halo-dev/components'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { readManual } from '../manual-content'
import source from '../../../docs/operations/workflow-manual.md?raw'
import licensesSource from '../../../docs/operations/open-source-licenses.md?raw'
import notoLicense from '../../../src/main/resources/eqsl/fonts/OFL-NotoSansSC.txt?raw'
import harmonyLicense from '../../../src/main/resources/eqsl/fonts/LICENSE-HarmonyOS-Sans.txt?raw'
import thirdPartyNotices from '../../../src/main/resources/licenses/THIRD-PARTY-NOTICES.txt?raw'

const chapters = [...readManual(source), ...readManual(licensesSource, '开源项目与许可')]
const licenseNotices = [
  { title: 'Noto 字体 — SIL Open Font License 1.1', text: notoLicense },
  { title: 'HarmonyOS Sans Fonts License Agreement', text: harmonyLicense },
  { title: '随插件分发的第三方组件许可', text: thirdPartyNotices },
]
const route = useRoute()
const router = useRouter()
const heading = ref<HTMLElement>()
const article = ref<HTMLElement>()
const readingPositions = new Map<number, number>()
const chapterIndex = (id: string) =>
  chapters.findIndex((chapter) => chapter.id === id || chapter.sectionIds.includes(id))
const index = computed(() => {
  const found = chapterIndex(route.hash.slice(1))
  return found < 0 ? 0 : found
})
const current = computed(() => chapters[index.value])
const sectionId = computed(() => {
  const id = route.hash.slice(1)
  return current.value.sectionIds.includes(id) ? id : undefined
})
const target = (id: string) => ({ path: route.path, query: route.query, hash: `#${id}` })

function followChapter(event: MouseEvent) {
  if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
  if (!(event.target instanceof Element)) return
  const link = event.target.closest('a')
  const href = link?.getAttribute('href')
  if (!href?.startsWith('#')) return
  const id = decodeURIComponent(href.slice(1))
  if (chapterIndex(id) < 0) return
  event.preventDefault()
  void router.push(target(id))
}

async function moveToReadingPosition() {
  await nextTick()
  // Halo can reset the page scroll after the route renders, including on a direct visit.
  await new Promise<number>((resolve) => requestAnimationFrame(resolve))
  if (!article.value) return
  const section = sectionId.value ? document.getElementById(sectionId.value) : null
  if (section && article.value.contains(section)) {
    section.scrollIntoView({ block: 'start' })
    section.focus({ preventScroll: true })
    return
  }
  window.scrollTo({ top: readingPositions.get(index.value) ?? 0, left: 0 })
  heading.value?.focus({ preventScroll: true })
}
watch([index, sectionId], ([next], [previous]) => {
  if (next !== previous) readingPositions.set(previous, window.scrollY)
  void moveToReadingPosition()
})
onMounted(() => {
  if (sectionId.value) void moveToReadingPosition()
})
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="使用手册">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext /></template>
    </VPageHeader>
    <div class="qsl-grid qsl-items-start qsl-gap-4 qsl-p-4 lg:qsl-grid-cols-[16rem_minmax(0,1fr)]">
      <VCard title="目录" class="lg:qsl-sticky lg:qsl-top-4">
        <nav
          aria-label="手册章节"
          tabindex="0"
          class="qsl-manual-toc qsl-flex qsl-flex-col qsl-gap-1"
        >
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
          ref="article"
          class="qsl-manual"
          :aria-label="current.title"
          @click="followChapter"
        >
          <div v-html="current.html" />
          <template v-if="current.id === '开源项目与许可'">
            <details v-for="notice in licenseNotices" :key="notice.title" class="qsl-mt-6">
              <summary class="qsl-cursor-pointer qsl-font-medium qsl-text-gray-900">
                {{ notice.title }}
              </summary>
              <pre class="qsl-mt-3">{{ notice.text }}</pre>
            </details>
          </template>
        </article>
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
@screen lg {
  .qsl-manual-toc {
    max-height: max(8rem, calc(100dvh - 9rem));
    overflow-y: auto;
  }
}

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
  @apply qsl-mb-3 qsl-mt-6 qsl-scroll-mt-4 qsl-text-base qsl-font-semibold qsl-text-gray-900;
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
