import { definePlugin } from '@halo-dev/ui-shared'
import { IconBookRead, IconTeam } from '@halo-dev/components'
import { markRaw } from 'vue'
import './style.css'

const permissions = ['plugin:qsl-management:use']

export default definePlugin({
  routes: [
    {
      parentName: 'Root',
      route: {
        path: '/qsl-team',
        name: 'QslTeam',
        component: () => import('./views/TeamOverview.vue'),
        meta: {
          title: '团队管理',
          permissions,
          menu: { name: '团队管理', group: '团队（站点）', priority: 10, icon: markRaw(IconTeam) },
        },
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-contacts',
        name: 'QslContacts',
        component: () => import('./views/ContactsLayout.vue'),
        meta: {
          title: '通联业务',
          permissions,
          menu: { name: '通联业务', group: 'QSL管理', priority: 20, icon: markRaw(IconBookRead) },
        },
        children: [
          {
            path: '',
            name: 'QslContactsOverview',
            component: () => import('./views/ContactsOverview.vue'),
          },
          {
            path: 'new',
            name: 'QslQsoCreate',
            component: () => import('./views/QsoCreate.vue'),
            meta: { title: '录入日志', permissions, menu: { name: '录入日志', priority: 10 } },
          },
          {
            path: 'records',
            name: 'QslQsoRecords',
            component: () => import('./views/QsoRecords.vue'),
            meta: { title: '通联记录', permissions, menu: { name: '通联记录', priority: 20 } },
          },
        ],
      },
    },
  ],
})
