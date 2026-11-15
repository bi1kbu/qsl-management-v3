import { definePlugin } from '@halo-dev/ui-shared'
import { IconBookRead, IconTeam } from '@halo-dev/components'
import { markRaw } from 'vue'
import { RouterView } from 'vue-router'
import './style.css'

const permissions = ['plugin:qsl-management:use']
const siteAuditPermissions = ['plugin:qsl-management:site-audit']

export default definePlugin({
  routes: [
    {
      parentName: 'Root',
      route: {
        path: '/qsl-manual',
        name: 'QslManual',
        component: () => import('./views/UserManual.vue'),
        meta: {
          title: '使用手册',
          menu: {
            name: '使用手册',
            group: '业余无线电管理系统',
            priority: 50,
            icon: markRaw(IconBookRead),
          },
        },
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-team',
        name: 'QslTeam',
        component: RouterView,
        children: [
          {
            path: '',
            name: 'QslTeamOverview',
            component: () => import('./views/TeamOverview.vue'),
          },
          {
            path: 'instances',
            name: 'QslInstanceManagement',
            component: () => import('./views/InstanceManagement.vue'),
            meta: {
              title: '实例管理',
              permissions,
              menu: { name: '实例管理', priority: 10 },
            },
          },
          {
            path: 'backup',
            name: 'QslBackup',
            component: () => import('./views/Backup.vue'),
            meta: {
              title: '备份与恢复',
              permissions: ['plugin:qsl-management:site-governance'],
              menu: { name: '备份与恢复', priority: 30 },
            },
          },
          {
            path: 'v2-migration',
            name: 'QslV2Migration',
            component: () => import('./views/V2Migration.vue'),
            meta: {
              title: '2.x 数据迁移',
              permissions: ['plugin:qsl-management:site-governance'],
              menu: { name: '2.x 数据迁移', priority: 40 },
            },
          },
          {
            path: 'assignment',
            name: 'QslCallsignAssignment',
            component: () => import('./views/CallsignAssignment.vue'),
            meta: {
              title: '更换所有者',
              permissions: ['plugin:qsl-management:site-governance'],
            },
          },
          {
            path: 'grants',
            name: 'QslTeamGrants',
            component: () => import('./views/TeamGrants.vue'),
            meta: {
              title: '授权管理',
              permissions: ['plugin:qsl-management:site-grants'],
              menu: { name: '授权管理', priority: 20 },
            },
          },
        ],
        meta: {
          title: '团队管理',
          permissions,
          menu: {
            name: '团队管理',
            group: '业余无线电管理系统',
            priority: 10,
            icon: markRaw(IconTeam),
          },
        },
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-reference',
        name: 'QslReference',
        component: RouterView,
        meta: {
          title: '公共资料',
          permissions,
          menu: {
            name: '公共资料',
            group: '业余无线电管理系统',
            priority: 20,
            icon: markRaw(IconBookRead),
          },
        },
        children: [
          {
            path: '',
            name: 'QslReferenceOverview',
            component: () => import('./views/ReferenceOverview.vue'),
          },
          {
            path: 'profiles',
            name: 'QslSharedProfilesSection',
            component: RouterView,
            meta: { title: '呼号档案', permissions, menu: { name: '呼号档案', priority: 10 } },
            children: [
              {
                path: '',
                name: 'QslSharedProfiles',
                component: () => import('./views/SharedProfiles.vue'),
              },
              {
                path: ':profileId',
                name: 'QslSharedProfileDetail',
                component: () => import('./views/SharedProfileDetail.vue'),
                meta: { title: '呼号档案详情' },
              },
            ],
          },
          {
            path: 'equipment',
            name: 'QslEquipmentModelsSection',
            component: RouterView,
            meta: { title: '电台设备库', permissions, menu: { name: '电台设备库', priority: 20 } },
            children: [
              {
                path: '',
                name: 'QslEquipmentModels',
                component: () => import('./views/EquipmentModels.vue'),
              },
              {
                path: 'proposals',
                name: 'QslEquipmentProposals',
                component: () => import('./views/EquipmentProposals.vue'),
                meta: { title: '待整理型号' },
              },
              {
                path: ':modelId',
                name: 'QslEquipmentModelDetail',
                component: () => import('./views/EquipmentModelDetail.vue'),
                meta: { title: '正式型号详情' },
              },
            ],
          },
          {
            path: 'bureaus',
            name: 'QslBureausSection',
            component: RouterView,
            meta: { title: '卡片局名录', permissions, menu: { name: '卡片局名录', priority: 30 } },
            children: [
              {
                path: '',
                name: 'QslBureaus',
                component: () => import('./views/Bureaus.vue'),
              },
              {
                path: 'new',
                name: 'QslBureauCreate',
                component: () => import('./views/BureauDetail.vue'),
                meta: { title: '新增卡片局' },
              },
              {
                path: ':bureauId',
                name: 'QslBureauDetail',
                component: () => import('./views/BureauDetail.vue'),
                meta: { title: '卡片局详情' },
              },
            ],
          },
        ],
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
          {
            path: 'activities',
            name: 'QslActivitiesSection',
            component: RouterView,
            meta: { title: '活动管理', permissions, menu: { name: '活动管理', priority: 30 } },
            children: [
              {
                path: '',
                name: 'QslActivities',
                component: () => import('./views/Activities.vue'),
              },
              {
                path: 'new',
                name: 'QslActivityCreate',
                component: () => import('./views/ActivityDetail.vue'),
                meta: { title: '新建活动' },
              },
              {
                path: ':activityId',
                name: 'QslActivityDetail',
                component: () => import('./views/ActivityDetail.vue'),
                meta: { title: '活动详情' },
              },
            ],
          },
          {
            path: 'imports',
            name: 'QslQsoImportsSection',
            component: RouterView,
            meta: { title: '日志导入', permissions },
            children: [
              {
                path: '',
                name: 'QslQsoImports',
                component: () => import('./views/QsoImports.vue'),
                meta: { title: '日志导入' },
              },
              {
                path: ':batchId',
                name: 'QslQsoImportDetail',
                component: () => import('./views/QsoImports.vue'),
                meta: { title: '导入批次' },
              },
              {
                path: ':batchId/entries/:number',
                name: 'QslQsoImportEntryReview',
                component: () => import('./views/ImportEntryReview.vue'),
                meta: { title: '导入条目核对' },
              },
            ],
          },
          {
            path: 'fills',
            name: 'QslQsoFillsSection',
            component: RouterView,
            meta: { title: '批量补空', permissions },
            children: [
              {
                path: '',
                name: 'QslQsoFills',
                component: () => import('./views/QsoFills.vue'),
              },
              {
                path: ':taskId',
                name: 'QslQsoFillDetail',
                component: () => import('./views/QsoFills.vue'),
                meta: { title: '补空任务' },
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
                meta: { title: '卡款与库存' },
              },
            ],
          },
          {
            path: 'applications',
            name: 'QslApplicationsSection',
            component: RouterView,
            meta: { title: '申请审核', permissions, menu: { name: '申请审核', priority: 25 } },
            children: [
              {
                path: '',
                name: 'QslApplications',
                component: () => import('./views/Applications.vue'),
              },
              {
                path: ':applicationId',
                name: 'QslApplicationDetail',
                component: () => import('./views/ApplicationDetail.vue'),
                meta: { title: '申请详情与办理' },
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
            path: 'eyeball',
            name: 'QslEyeballSection',
            component: RouterView,
            meta: { title: '眼球换卡', permissions, menu: { name: '眼球换卡', priority: 40 } },
            children: [
              {
                path: '',
                name: 'QslEyeballExchanges',
                component: () => import('./views/EyeballExchanges.vue'),
              },
              {
                path: 'new',
                name: 'QslEyeballCreate',
                component: () => import('./views/EyeballExchangeDetail.vue'),
                meta: { title: '新增眼球登记' },
              },
              {
                path: ':exchangeId',
                name: 'QslEyeballDetail',
                component: () => import('./views/EyeballExchangeDetail.vue'),
                meta: { title: '眼球登记详情' },
              },
            ],
          },
          {
            path: 'builds',
            name: 'QslCardBuildsSection',
            component: RouterView,
            meta: { title: '批量建卡', permissions },
            children: [
              {
                path: '',
                name: 'QslCardBuilds',
                component: () => import('./views/CardBuilds.vue'),
              },
              {
                path: ':taskId',
                name: 'QslCardBuildDetail',
                component: () => import('./views/CardBuilds.vue'),
                meta: { title: '批量建卡任务' },
              },
            ],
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
          {
            path: 'received',
            name: 'QslReceivedSection',
            component: RouterView,
            meta: { title: '已收卡片', permissions, menu: { name: '已收卡片', priority: 70 } },
            children: [
              {
                path: '',
                name: 'QslReceivedItems',
                component: () => import('./views/ReceivedItems.vue'),
              },
              {
                path: 'new',
                name: 'QslReceivedCreate',
                component: () => import('./views/ReceivedItemDetail.vue'),
                meta: { title: '登记收到实物' },
              },
              {
                path: ':receivedId',
                name: 'QslReceivedDetail',
                component: () => import('./views/ReceivedItemDetail.vue'),
                meta: { title: '收到实物详情' },
              },
            ],
          },
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-shipping',
        name: 'QslCrossShipping',
        component: () => import('./views/CrossParcelLayout.vue'),
        meta: {
          title: '跨呼号寄送',
          permissions: ['plugin:qsl-management:cross-shipping'],
          menu: {
            name: '跨呼号寄送',
            group: '业余无线电管理系统',
            priority: 30,
            icon: markRaw(IconBookRead),
          },
        },
        children: [
          {
            path: '',
            name: 'QslCrossParcels',
            component: () => import('./views/ParcelRecords.vue'),
          },
          {
            path: 'packing',
            name: 'QslCrossParcelCreate',
            component: () => import('./views/ParcelCreate.vue'),
            meta: { title: '跨呼号打包' },
          },
          {
            path: ':parcelId',
            name: 'QslCrossParcelDetail',
            component: () => import('./views/ParcelDetail.vue'),
            meta: { title: '整包详情' },
          },
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-audit',
        name: 'QslSiteAudit',
        component: () => import('./views/SiteAuditLayout.vue'),
        meta: {
          title: '全站审计',
          permissions: siteAuditPermissions,
          menu: {
            name: '全站审计',
            group: '业余无线电管理系统',
            priority: 40,
            icon: markRaw(IconBookRead),
          },
        },
        children: [
          {
            path: '',
            name: 'QslSiteAuditOverview',
            component: () => import('./views/SiteAuditOverview.vue'),
          },
          {
            path: 'logs',
            name: 'QslSiteAuditLog',
            component: () => import('./views/SiteAuditLog.vue'),
            meta: {
              title: '全站系统日志',
              permissions: siteAuditPermissions,
              menu: { name: '全站系统日志', priority: 10 },
            },
          },
          {
            path: 'qsos',
            name: 'QslSiteQsosSection',
            component: RouterView,
            meta: {
              title: '分呼号通联记录',
              permissions: siteAuditPermissions,
              menu: { name: '分呼号通联记录', priority: 20 },
            },
            children: [
              {
                path: '',
                name: 'QslSiteQsos',
                component: () => import('./views/SiteBusinessRecords.vue'),
                props: { resource: 'Qso' },
              },
              {
                path: ':qsoId',
                name: 'QslSiteQsoDetail',
                component: () => import('./views/SiteBusinessDetail.vue'),
                props: { resource: 'Qso' },
                meta: { title: '通联记录核查' },
              },
            ],
          },
          {
            path: 'cards',
            name: 'QslSiteCardsSection',
            component: RouterView,
            meta: {
              title: '分呼号卡片纪录',
              permissions: siteAuditPermissions,
              menu: { name: '分呼号卡片纪录', priority: 30 },
            },
            children: [
              {
                path: '',
                name: 'QslSiteCards',
                component: () => import('./views/SiteBusinessRecords.vue'),
                props: { resource: 'Card' },
              },
              {
                path: ':cardId',
                name: 'QslSiteCardDetail',
                component: () => import('./views/SiteBusinessDetail.vue'),
                props: { resource: 'Card' },
                meta: { title: '卡片记录核查' },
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
            path: 'audit',
            name: 'QslCallsignAudit',
            component: () => import('./views/InstanceAudit.vue'),
            meta: { title: '呼号日志', permissions },
          },
          {
            path: 'grants',
            name: 'QslCallsignGrants',
            component: () => import('./views/CallsignGrants.vue'),
            meta: { title: '共享授权', permissions, menu: { name: '共享授权', priority: 30 } },
          },
          {
            path: 'profile',
            name: 'QslCallsignProfile',
            component: () => import('./views/CallsignProfile.vue'),
            meta: { title: '基本资料', permissions, menu: { name: '基本资料', priority: 10 } },
          },
          {
            path: 'applications',
            name: 'QslApplicationSettings',
            component: () => import('./views/ApplicationSettings.vue'),
            meta: { title: '申请设置', permissions, menu: { name: '申请设置', priority: 20 } },
          },
        ],
      },
    },
  ],
})
