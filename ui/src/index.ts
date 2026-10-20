import { definePlugin } from '@halo-dev/ui-shared'
import { IconBookRead, IconTeam } from '@halo-dev/components'
import { markRaw } from 'vue'
import { RouterView } from 'vue-router'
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
        component: () => import('./views/InstanceLayout.vue'),
        props: { module: 'contacts' },
        meta: {
          title: '通联业务',
          qslInstance: true,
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
            name: 'QslQsoRecordsSection',
            component: RouterView,
            meta: { title: '通联记录', permissions, menu: { name: '通联记录', priority: 20 } },
            children: [
              {
                path: '',
                name: 'QslQsoRecords',
                component: () => import('./views/QsoRecords.vue'),
              },
              {
                path: ':qsoId',
                name: 'QslQsoDetail',
                component: () => import('./views/QsoDetail.vue'),
                meta: { title: '通联详情' },
              },
              {
                path: ':qsoId/edit',
                name: 'QslQsoEdit',
                component: () => import('./views/QsoEdit.vue'),
                meta: { title: '编辑通联' },
              },
            ],
          },
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-cards',
        name: 'QslCards',
        component: () => import('./views/InstanceLayout.vue'),
        props: { module: 'cards' },
        meta: {
          title: '卡片管理',
          qslInstance: true,
          permissions,
          menu: { name: '卡片管理', group: 'QSL管理', priority: 30, icon: markRaw(IconBookRead) },
        },
        children: [
          {
            path: '',
            name: 'QslCardsOverview',
            component: () => import('./views/CardsOverview.vue'),
          },
          {
            path: 'records',
            name: 'QslCardRecordsSection',
            component: RouterView,
            meta: { title: '卡片记录', permissions, menu: { name: '卡片记录', priority: 10 } },
            children: [
              {
                path: '',
                name: 'QslCardRecords',
                component: () => import('./views/CardRecords.vue'),
              },
              {
                path: ':cardId',
                name: 'QslCardDetail',
                component: () => import('./views/CardDetail.vue'),
                meta: { title: '卡片详情' },
              },
              {
                path: ':cardId/edit',
                name: 'QslCardEdit',
                component: () => import('./views/CardEdit.vue'),
                meta: { title: '编辑卡片内容' },
              },
            ],
          },
          {
            path: 'stock',
            name: 'QslStockSection',
            component: RouterView,
            meta: { title: '库存管理', permissions, menu: { name: '库存管理', priority: 20 } },
            children: [
              { path: '', name: 'QslStock', component: () => import('./views/StockDesigns.vue') },
              {
                path: 'new',
                name: 'QslDesignCreate',
                component: () => import('./views/CardDesignCreate.vue'),
                meta: { title: '新建卡款' },
              },
              {
                path: ':designId',
                name: 'QslDesignDetail',
                component: () => import('./views/CardDesignDetail.vue'),
                meta: { title: '卡款与印刷批次' },
              },
            ],
          },
          {
            path: 'create',
            name: 'QslCardCreate',
            component: () => import('./views/CardCreate.vue'),
            meta: { title: 'QSL 制卡', permissions, menu: { name: 'QSL 制卡', priority: 30 } },
          },
          {
            path: 'packing',
            name: 'QslParcelCreate',
            component: () => import('./views/ParcelCreate.vue'),
            meta: { title: '卡片打包', permissions, menu: { name: '卡片打包', priority: 50 } },
          },
          {
            path: 'parcels',
            name: 'QslParcelsSection',
            component: RouterView,
            meta: { title: '包裹投递', permissions, menu: { name: '包裹投递', priority: 60 } },
            children: [
              {
                path: '',
                name: 'QslParcels',
                component: () => import('./views/ParcelRecords.vue'),
              },
              {
                path: ':parcelId',
                name: 'QslParcelDetail',
                component: () => import('./views/ParcelDetail.vue'),
                meta: { title: '包裹详情' },
              },
            ],
          },
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-callsign',
        name: 'QslCallsign',
        component: () => import('./views/InstanceLayout.vue'),
        props: { module: 'callsign' },
        meta: {
          title: '呼号管理',
          permissions,
          qslInstance: true,
          menu: { name: '呼号管理', group: 'QSL管理', priority: 40, icon: markRaw(IconTeam) },
        },
        children: [
          {
            path: '',
            name: 'QslCallsignOverview',
            component: () => import('./views/CallsignOverview.vue'),
          },
          {
            path: 'profile',
            name: 'QslCallsignProfile',
            component: () => import('./views/CallsignProfile.vue'),
            meta: { title: '基本资料', permissions, menu: { name: '基本资料', priority: 10 } },
          },
        ],
      },
    },
  ],
})
