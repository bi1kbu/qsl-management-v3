import { definePlugin } from '@halo-dev/ui-shared'
import { IconBookRead, IconSettings, IconTeam } from '@halo-dev/components'
import { markRaw } from 'vue'
import { RouterView, type RouteLocation } from 'vue-router'
import './style.css'

const permissions = ['plugin:qsl-management-v3:use']
const siteAuditPermissions = ['plugin:qsl-management-v3:site-audit']
const siteGovernancePermissions = ['plugin:qsl-management-v3:site-governance']

const invitationRoute = {
  path: '/qsl-invitations',
  component: () => import('./views/RegistrationInvitations.vue'),
  meta: {
    title: '邀请注册',
    menu: {
      name: '邀请注册',
      group: '业余无线电管理系统',
      priority: 45,
      icon: markRaw(IconTeam),
    },
  },
}

const manualRoute = {
  path: '/qsl-manual',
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
}

export default definePlugin({
  extensionPoints: {
    'default:editor:extension:create': async () => {
      const { qslShortcodeExtension } = await import('./shortcodeEditor')
      return [qslShortcodeExtension]
    },
  },
  // UC Root supplies its login guard; hidden API roles do not expose UI permissions.
  ucRoutes: [
    {
      parentName: 'Root',
      route: {
        path: '/qsl-profile',
        name: 'QslSelfProfiles',
        component: () => import('./views/SelfProfiles.vue'),
        meta: {
          title: '我的呼号',
          menu: {
            name: '我的呼号',
            group: '业余无线电管理系统',
            priority: 30,
            icon: markRaw(IconBookRead),
          },
        },
      },
    },
    {
      parentName: 'Root',
      route: { ...invitationRoute, name: 'QslRegistrationInvitations' },
    },
    {
      parentName: 'Root',
      route: { ...manualRoute, name: 'QslUcManual' },
    },
  ],
  routes: [
    {
      parentName: 'Root',
      route: { ...invitationRoute, name: 'QslConsoleRegistrationInvitations' },
    },
    {
      parentName: 'Root',
      route: { ...manualRoute, name: 'QslManual' },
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
            redirect: { name: 'QslBackup' },
          },
          {
            path: 'v2-migration',
            redirect: { name: 'QslV2Migration' },
          },
          {
            path: 'assignment',
            name: 'QslCallsignAssignment',
            component: () => import('./views/CallsignAssignment.vue'),
            meta: {
              title: '更换所有者',
              permissions: ['plugin:qsl-management-v3:site-governance'],
            },
          },
          {
            path: 'grants',
            name: 'QslTeamGrants',
            component: () => import('./views/TeamGrants.vue'),
            meta: {
              title: '授权管理',
              permissions: ['plugin:qsl-management-v3:site-grants'],
              menu: { name: '授权管理', priority: 20 },
            },
          },
          {
            path: 'claim-reviews',
            name: 'QslProfileClaimReviews',
            component: () => import('./views/ProfileClaimReviewPage.vue'),
            meta: {
              title: '呼号认领审核',
              permissions: ['plugin:qsl-management-v3:claim-review'],
              qslInstance: false,
              menu: { name: '呼号认领审核', priority: 30 },
            },
          },
          {
            path: 'qrz-settings',
            redirect: { name: 'QslQrzSettings' },
          },
          {
            path: 'mail',
            name: 'QslTeamMail',
            component: () => import('./views/TeamMail.vue'),
            meta: {
              title: '邮件发送',
              permissions: ['plugin:qsl-management-v3:mail-send'],
              qslInstance: false,
              menu: { name: '邮件发送', priority: 40 },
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
        path: '/qsl-system-settings',
        name: 'QslSystemSettings',
        component: RouterView,
        meta: {
          title: '系统设置',
          permissions: siteGovernancePermissions,
          menu: {
            name: '系统设置',
            group: '业余无线电管理系统',
            priority: 42,
            icon: markRaw(IconSettings),
          },
        },
        children: [
          {
            path: '',
            name: 'QslSystemSettingsOverview',
            component: () => import('./views/SystemSettingsOverview.vue'),
          },
          {
            path: 'backup',
            name: 'QslBackup',
            component: () => import('./views/Backup.vue'),
            meta: {
              title: '备份与恢复',
              permissions: siteGovernancePermissions,
              menu: { name: '备份与恢复', priority: 10 },
            },
          },
          {
            path: 'data-transfer',
            name: 'QslReferenceDataTransfer',
            component: () => import('./views/ReferenceDataTransfer.vue'),
            meta: {
              title: '导入与导出',
              permissions: siteGovernancePermissions,
              menu: { name: '导入与导出', priority: 15 },
            },
          },
          {
            path: 'v2-migration',
            name: 'QslV2Migration',
            component: () => import('./views/V2Migration.vue'),
            meta: {
              title: '2.x 数据迁移',
              permissions: siteGovernancePermissions,
              menu: { name: '2.x 数据迁移', priority: 20 },
            },
          },
          {
            path: 'qrz-settings',
            name: 'QslQrzSettings',
            component: () => import('./views/EqslQrzSettings.vue'),
            meta: {
              title: 'QRZ邮箱查询设置',
              permissions: siteGovernancePermissions,
              menu: { name: 'QRZ邮箱查询设置', priority: 30 },
            },
          },
          {
            path: 'eqsl-fonts',
            name: 'QslEqslFonts',
            component: () => import('./views/EqslFonts.vue'),
            meta: {
              title: '电子卡字体',
              permissions: siteGovernancePermissions,
              menu: { name: '电子卡字体', priority: 40 },
            },
          },
          {
            path: 'paper-mail',
            name: 'QslPaperMailSiteSettings',
            component: () => import('./views/PaperMailSiteSettings.vue'),
            meta: {
              title: '纸卡自动通知',
              permissions: siteGovernancePermissions,
              menu: { name: '纸卡自动通知', priority: 45 },
            },
          },
          {
            path: 'telemetry',
            name: 'QslTelemetrySettings',
            component: () => import('./views/TelemetrySettings.vue'),
            meta: {
              title: '用户体验改善计划',
              permissions: siteGovernancePermissions,
              menu: { name: '用户体验改善计划', priority: 47 },
            },
          },
          {
            path: 'shared-contest-presets',
            name: 'QslSharedContestPresets',
            component: () => import('./views/SharedContestPresets.vue'),
            meta: {
              title: '共享竞赛预设',
              permissions: siteGovernancePermissions,
              menu: { name: '共享竞赛预设', priority: 50 },
            },
          },
        ],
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
          qslInstance: 'station',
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
            meta: { title: '通联日志', permissions, menu: { name: '通联日志', priority: 20 } },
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
          title: '实体卡片',
          qslInstance: 'cards',
          permissions,
          menu: { name: '实体卡片', group: 'QSL管理', priority: 30, icon: markRaw(IconBookRead) },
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
                props: { deliveryForm: 'PAPER' },
                beforeEnter: (to) =>
                  to.query.deliveryForm === 'ELECTRONIC'
                    ? {
                        name: 'QslEqslRecords',
                        query: { ...to.query, deliveryForm: undefined },
                        hash: to.hash,
                      }
                    : undefined,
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
            path: 'paper-mail',
            name: 'QslPaperMail',
            component: () => import('./views/PaperMail.vue'),
            meta: { title: '纸卡邮件', permissions, menu: { name: '纸卡邮件', priority: 70 } },
          },
          {
            path: 'print-tools',
            name: 'QslPrintTools',
            component: () => import('./views/PrintTools.vue'),
            meta: {
              title: '打印工具',
              permissions: ['plugin:qsl-management-v3:print'],
              menu: { name: '打印工具', priority: 80 },
            },
          },
          // Redirect saved links to the new sections without adding aliases with duplicate menu metadata.
          ...[
            ['eqsl-cards/:cardId', 'QslEqslCardDetail'],
            ['eqsl-send', 'QslEqslSend'],
            ['eqsl-send/:taskId', 'QslEqslTask'],
            ['eqsl-templates', 'QslEqslTemplates'],
            ['eqsl-templates/new', 'QslEqslTemplateCreate'],
            ['eqsl-templates/:templateId', 'QslEqslTemplateEdit'],
            ['eqsl-mail-templates', 'QslEqslMailTemplates'],
            ['eqsl-mail-templates/new', 'QslEqslMailTemplateCreate'],
            ['eqsl-mail-templates/:templateId', 'QslEqslMailTemplateEdit'],
            ['eqsl-qrz-settings', 'QslQrzSettings'],
            ['eyeball', 'QslEyeballExchanges'],
            ['eyeball/new', 'QslEyeballCreate'],
            ['eyeball/:exchangeId', 'QslEyeballDetail'],
            ['received', 'QslReceivedItems'],
            ['received/new', 'QslReceivedCreate'],
            ['received/:receivedId', 'QslReceivedDetail'],
          ].map(([path, name]) => ({
            path,
            redirect: ({ params, query, hash }: RouteLocation) => ({ name, params, query, hash }),
          })),
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-eqsl',
        name: 'QslEqsl',
        component: () => import('./views/InstanceLayout.vue'),
        props: { module: 'eqsl' },
        meta: {
          title: '电子卡片',
          qslInstance: 'cards',
          permissions,
          menu: { name: '电子卡片', group: 'QSL管理', priority: 35, icon: markRaw(IconBookRead) },
        },
        children: [
          {
            path: '',
            name: 'QslEqslOverview',
            component: () => import('./views/EqslOverview.vue'),
          },
          {
            path: 'records',
            name: 'QslEqslRecordsSection',
            component: RouterView,
            meta: { title: '电子卡记录', permissions, menu: { name: '电子卡记录', priority: 10 } },
            children: [
              {
                path: '',
                name: 'QslEqslRecords',
                component: () => import('./views/CardRecords.vue'),
                props: { deliveryForm: 'ELECTRONIC' },
              },
              {
                path: ':cardId',
                name: 'QslEqslCardDetail',
                component: () => import('./views/EqslCardDetail.vue'),
                meta: { title: '电子卡详情' },
              },
            ],
          },
          {
            path: 'build',
            name: 'QslEqslBuild',
            component: () => import('./views/EqslBuild.vue'),
            meta: { title: '电子卡制卡', permissions, menu: { name: '电子卡制卡', priority: 15 } },
          },
          {
            path: 'build/:taskId',
            name: 'QslEqslBuildTask',
            component: () => import('./views/EqslTask.vue'),
            meta: { title: '电子卡制卡任务', permissions },
          },
          {
            path: 'send',
            name: 'QslEqslSend',
            component: () => import('./views/EqslSend.vue'),
            meta: { title: '电子卡发卡', permissions, menu: { name: '电子卡发卡', priority: 20 } },
          },
          {
            path: 'send/:taskId',
            name: 'QslEqslTask',
            component: () => import('./views/EqslTask.vue'),
            meta: { title: '电子卡发卡任务', permissions },
          },
          {
            path: 'templates',
            name: 'QslEqslTemplatesSection',
            component: RouterView,
            meta: { title: '电子卡模板', permissions, menu: { name: '电子卡模板', priority: 30 } },
            children: [
              {
                path: '',
                name: 'QslEqslTemplates',
                component: () => import('./views/EqslTemplates.vue'),
              },
              {
                path: 'new',
                name: 'QslEqslTemplateCreate',
                component: () => import('./views/EqslTemplateEditor.vue'),
                meta: { title: '设计电子卡模板' },
              },
              {
                path: ':templateId',
                name: 'QslEqslTemplateEdit',
                component: () => import('./views/EqslTemplateEditor.vue'),
                meta: { title: '电子卡模板详情' },
              },
            ],
          },
          {
            path: 'mail-templates',
            name: 'QslEqslMailTemplatesSection',
            component: RouterView,
            meta: {
              title: '邮件文字模板',
              permissions,
              menu: { name: '邮件文字模板', priority: 40 },
            },
            children: [
              {
                path: '',
                name: 'QslEqslMailTemplates',
                component: () => import('./views/EqslMailTemplates.vue'),
              },
              {
                path: 'new',
                name: 'QslEqslMailTemplateCreate',
                component: () => import('./views/EqslMailTemplateEditor.vue'),
                meta: { title: '新建邮件模板' },
              },
              {
                path: ':templateId',
                name: 'QslEqslMailTemplateEdit',
                component: () => import('./views/EqslMailTemplateEditor.vue'),
                meta: { title: '邮件模板详情' },
              },
            ],
          },
          {
            path: 'qrz-settings',
            redirect: { name: 'QslQrzSettings' },
          },
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-eyeball',
        name: 'QslEyeballSection',
        component: () => import('./views/InstanceLayout.vue'),
        props: { module: 'eyeball' },
        meta: {
          title: '眼球换卡',
          qslInstance: 'cards',
          permissions,
          menu: { name: '眼球换卡', group: 'QSL管理', priority: 36, icon: markRaw(IconBookRead) },
        },
        children: [
          { path: '', name: 'QslEyeballHome', redirect: { name: 'QslEyeballExchanges' } },
          {
            path: 'activities',
            name: 'QslEyeballActivities',
            component: () => import('./views/EyeballActivities.vue'),
            meta: { title: '换卡活动', permissions, menu: { name: '换卡活动', priority: 10 } },
          },
          {
            path: 'applications',
            name: 'QslEyeballApplicationsSection',
            component: RouterView,
            meta: {
              title: '线上换卡审核',
              permissions,
              menu: { name: '线上换卡审核', priority: 20 },
            },
            children: [
              {
                path: '',
                name: 'QslEyeballApplications',
                component: () => import('./views/Applications.vue'),
                props: { eyeballOnly: true },
              },
              {
                path: ':applicationId',
                name: 'QslEyeballApplicationDetail',
                component: () => import('./views/ApplicationDetail.vue'),
                meta: { title: '线上换卡申请详情' },
              },
            ],
          },
          {
            path: 'create',
            name: 'QslEyeballCreateSection',
            component: RouterView,
            meta: { title: '创建眼球卡', permissions, menu: { name: '创建眼球卡', priority: 30 } },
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
            path: 'preissued',
            name: 'QslPreissuedCards',
            component: () => import('./views/PreissuedCards.vue'),
            meta: { title: '预制与发卡', permissions, menu: { name: '预制与发卡', priority: 35 } },
          },
          {
            path: 'production',
            name: 'QslEyeballProductionSection',
            component: RouterView,
            meta: { title: '制卡签发', permissions, menu: { name: '制卡签发', priority: 40 } },
            children: [
              {
                path: '',
                name: 'QslEyeballProduction',
                component: () => import('./views/CardRecords.vue'),
                props: { deliveryForm: 'PAPER', eyeballOnly: true },
              },
              {
                path: ':cardId',
                name: 'QslEyeballCardDetail',
                component: () => import('./views/CardDetail.vue'),
                meta: { title: '眼球卡详情' },
              },
            ],
          },
          {
            path: 'packing',
            name: 'QslEyeballPacking',
            component: () => import('./views/ParcelCreate.vue'),
            props: { eyeballOnly: true },
            meta: { title: '卡片打包', permissions, menu: { name: '卡片打包', priority: 50 } },
          },
          {
            path: 'parcels',
            name: 'QslEyeballParcelsSection',
            component: RouterView,
            meta: { title: '包裹投递', permissions, menu: { name: '包裹投递', priority: 60 } },
            children: [
              {
                path: '',
                name: 'QslEyeballParcels',
                component: () => import('./views/ParcelRecords.vue'),
                props: { eyeballOnly: true },
              },
              {
                path: ':parcelId',
                name: 'QslEyeballParcelDetail',
                component: () => import('./views/ParcelDetail.vue'),
                meta: { title: '包裹详情' },
              },
            ],
          },
          { path: 'new', redirect: { name: 'QslEyeballCreate' } },
          {
            path: ':exchangeId',
            redirect: (to) => ({ name: 'QslEyeballDetail', params: to.params, query: to.query }),
          },
        ],
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-received',
        name: 'QslReceivedSection',
        component: () => import('./views/InstanceLayout.vue'),
        props: { module: 'received' },
        meta: {
          title: '收卡管理',
          qslInstance: 'cards',
          permissions,
          menu: { name: '收卡管理', group: 'QSL管理', priority: 37, icon: markRaw(IconBookRead) },
        },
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
    },
    {
      parentName: 'Root',
      route: {
        path: '/qsl-shipping',
        name: 'QslCrossShipping',
        component: () => import('./views/CrossParcelLayout.vue'),
        meta: {
          title: '跨呼号寄送',
          permissions: ['plugin:qsl-management-v3:cross-shipping'],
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
          qslInstance: 'station',
          menu: {
            name: '呼号管理',
            group: '业余无线电管理系统',
            priority: 25,
            icon: markRaw(IconTeam),
          },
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
            meta: {
              title: '卡片申请设置',
              permissions,
              menu: { name: '卡片申请设置', priority: 20 },
            },
          },
          {
            path: 'claim-reviews',
            redirect: { name: 'QslProfileClaimReviews' },
          },
        ],
      },
    },
  ],
})
